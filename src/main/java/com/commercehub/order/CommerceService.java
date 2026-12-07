package com.commercehub.order;

import static com.commercehub.order.OrderAccess.assertMatchingHash;
import static com.commercehub.order.OrderAccess.assertOwner;
import static com.commercehub.order.OrderAccess.hash;
import static com.commercehub.order.OrderAccess.isAccessKey;
import static com.commercehub.order.OrderAccess.normalizeItems;
import static com.commercehub.order.OrderAccess.requestFingerprint;
import static com.commercehub.order.OrderAccess.requireCustomer;
import static com.commercehub.order.OrderAccess.validateHeaders;

import com.commercehub.api.CommerceException;
import com.commercehub.events.OrderEventWriter;
import com.commercehub.inventory.ExternalStockHoldPort;
import com.commercehub.inventory.ExternalStockHoldPort.HoldItem;
import com.commercehub.inventory.ExternalStockHoldPort.HoldOutcome;
import com.commercehub.inventory.ExternalStockHoldPort.HoldRequest;
import com.commercehub.inventory.ExternalStockHoldPort.HoldStatus;
import com.commercehub.offers.OfferDtos.BusinessView;
import com.commercehub.offers.OfferDtos.StockAuthority;
import com.commercehub.offers.OfferRepository;
import com.commercehub.order.CommerceResponses.OrderQuote;
import com.commercehub.order.CommerceResponses.OrderReceipt;
import com.commercehub.order.CommerceResponses.OrderResponse;
import com.commercehub.order.CommerceResponses.QuoteResponse;
import com.commercehub.order.OrderQuoteRevalidator.QuoteChangedException;
import com.commercehub.order.OrderRepository.StoredOrder;
import com.commercehub.quotes.QuoteRepository.StoredQuote;
import com.commercehub.quotes.QuoteService;
import com.commercehub.security.SyntheticPrincipal;
import com.commercehub.security.SyntheticSessionService;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class CommerceService {
  private static final Duration HOLD_TIMEOUT = Duration.ofSeconds(2);
  private static final Logger LOGGER = LoggerFactory.getLogger(CommerceService.class);

  private final DemoPricingService pricing;
  private final OrderRepository orders;
  private final TransactionTemplate transactions;
  private final OrderEventWriter events;
  private final QuoteService quotes;
  private final OrderQuoteRevalidator revalidator;
  private final OfferRepository offers;
  private final ExternalStockHoldPort externalHolds;

  public CommerceService(
      DemoPricingService pricing,
      OrderRepository orders,
      TransactionTemplate transactions,
      OrderEventWriter events,
      QuoteService quotes,
      Clock clock,
      OfferRepository offers,
      Optional<ExternalStockHoldPort> externalHolds) {
    this.pricing = pricing;
    this.orders = orders;
    this.transactions = transactions;
    this.events = events;
    this.quotes = quotes;
    this.revalidator = new OrderQuoteRevalidator(pricing, clock);
    this.offers = offers;
    this.externalHolds = externalHolds.orElse(null);
  }

  public QuoteResponse quote(CommerceRequests.Order request) {
    return quote(request, null);
  }

  public QuoteResponse quote(CommerceRequests.Order request, SyntheticPrincipal principal) {
    Map<UUID, Integer> quantities = normalizeItems(request);
    if (quotes != null) {
      return new QuoteResponse(quotes.createOrReuseQuote(
          request.businessId(), quantities, request.promoCode(), principal));
    }
    return new QuoteResponse(pricing.calculate(quantities, request.promoCode(), false));
  }

  public OrderResponse createOrder(
      CommerceRequests.Order request,
      String idempotencyKey,
      String accessKey,
      SyntheticPrincipal principal) {
    validateHeaders(idempotencyKey, accessKey, principal);
    Map<UUID, Integer> quantities = normalizeItems(request);
    String requestHash = hash(requestFingerprint(
        request.businessId(), quantities, request.promoCode(), request.quoteId()));
    UUID effectiveBusinessId = request.businessId() != null
        ? request.businessId()
        : SyntheticSessionService.DEFAULT_BUSINESS_ID;

    try {
      Optional<StoredOrder> existing = findMatchingAttempt(request, idempotencyKey, requestHash, accessKey, principal);
      if (existing.isPresent()) {
        return recoverExistingOrder(existing.get());
      }
      StockAuthority authority = resolveStockAuthority(effectiveBusinessId, request.quoteId());
      OrderResponse placed = transactions.execute(status -> placeTransaction(
          request, quantities, effectiveBusinessId, idempotencyKey, accessKey, requestHash, principal, authority));
      if (!"PENDING_HOLD".equals(placed.order().status())) {
        return placed;
      }
      StoredOrder stored = orders.findStoredOrder(placed.order().orderId()).orElseThrow(OrderAccess::orderNotFound);
      return placed.duplicate()
          ? recoverExistingOrder(stored)
          : applyHoldTransition(stored, acquireHoldSafely(effectiveBusinessId, placed.order()), false);
    } catch (DuplicateKeyException duplicate) {
      StoredOrder existing = findMatchingAttempt(request, idempotencyKey, requestHash, accessKey, principal)
          .orElseThrow(() -> duplicate);
      return recoverExistingOrder(existing);
    } catch (QuoteChangedException changed) {
      OrderQuote refreshedQuote = quotes.createOrReuseQuote(
          changed.businessId(), quantities, request.promoCode(), principal);
      throw new CommerceException(
          HttpStatus.CONFLICT,
          "QUOTE_CHANGED",
          "Prices changed since your quote was created",
          Map.of("changedLines", changed.changedLines(), "refreshedQuote", refreshedQuote));
    }
  }

  public OrderResponse findOrder(UUID orderId, String accessKey, SyntheticPrincipal principal) {
    requireCustomer(principal);
    if (principal == null && !isAccessKey(accessKey)) {
      throw OrderAccess.orderNotFound();
    }

    StoredOrder stored = orders.findStoredOrder(orderId).orElseThrow(OrderAccess::orderNotFound);
    assertOwner(stored, accessKey, principal);
    if ("PENDING_HOLD".equals(stored.status())) {
      return reconcilePendingHold(stored, false, false);
    }
    OrderReceipt receipt = orders.findReceipt(orderId).orElseThrow(OrderAccess::orderNotFound);
    return new OrderResponse(receipt, false);
  }

  private StockAuthority resolveStockAuthority(UUID businessId, UUID quoteId) {
    if (offers == null) {
      return StockAuthority.LOCAL;
    }
    Optional<BusinessView> business = offers.findBusinessById(businessId);
    if (business.isEmpty() && quoteId == null) {
      throw new CommerceException(HttpStatus.NOT_FOUND, "BUSINESS_NOT_FOUND", "Business was not found");
    }
    // An unknown business on a quoted request is handled by the existing quote ownership and mismatch checks.
    return business.map(BusinessView::stockAuthority).orElse(StockAuthority.LOCAL);
  }

  private OrderResponse placeTransaction(
      CommerceRequests.Order request,
      Map<UUID, Integer> quantities,
      UUID businessId,
      String idempotencyKey,
      String accessKey,
      String requestHash,
      SyntheticPrincipal principal,
      StockAuthority authority) {
    StoredQuote acceptedQuote = lockQuote(request.quoteId());
    Optional<StoredOrder> replay = findMatchingAttempt(request, idempotencyKey, requestHash, accessKey, principal);
    if (replay.isPresent()) {
      return readReceipt(replay.get());
    }

    OrderQuote quote = resolveOrderQuote(request, quantities, businessId, principal, acceptedQuote, authority);
    boolean local = authority == StockAuthority.LOCAL;
    if (local) {
      decrementLocalStock(quantities);
    }
    UUID orderId = persistOrderRecord(idempotencyKey, accessKey, requestHash, principal, businessId, quote,
        local ? "CONFIRMED" : "PENDING_HOLD", local ? null : "HOLD_REQUESTED");
    if (acceptedQuote != null) {
      quotes.markConsumed(acceptedQuote.quote().quoteId());
    }
    OrderReceipt receipt = orders.findReceipt(orderId).orElseThrow();
    if (local) {
      events.append(receipt);
      logOrderCreated(receipt);
    }
    return new OrderResponse(receipt, false);
  }

  private void decrementLocalStock(Map<UUID, Integer> quantities) {
    for (Map.Entry<UUID, Integer> item : quantities.entrySet()) {
      if (!orders.decrementStock(item.getKey(), item.getValue())) {
        throw new CommerceException(HttpStatus.CONFLICT, "INSUFFICIENT_STOCK", "A product is no longer available");
      }
    }
  }

  private Optional<StoredOrder> findMatchingAttempt(
      CommerceRequests.Order request,
      String idempotencyKey,
      String requestHash,
      String accessKey,
      SyntheticPrincipal principal) {
    Optional<StoredOrder> byKey = orders.findByIdempotencyKey(idempotencyKey);
    Optional<StoredOrder> matching = byKey.or(
        () -> Optional.ofNullable(request.quoteId()).flatMap(orders::findByQuoteId));
    return matching.map(existing -> {
      assertOwner(existing, accessKey, principal);
      assertMatchingHash(existing, requestHash, byKey.isEmpty());
      return existing;
    });
  }

  private OrderResponse readReceipt(StoredOrder existing) {
    return new OrderResponse(orders.findReceipt(existing.id()).orElseThrow(OrderAccess::orderNotFound), true);
  }

  private OrderQuote resolveOrderQuote(
      CommerceRequests.Order request,
      Map<UUID, Integer> quantities,
      UUID businessId,
      SyntheticPrincipal principal,
      StoredQuote acceptedQuote,
      StockAuthority authority) {
    if (acceptedQuote != null) {
      return revalidator.revalidate(acceptedQuote, request, quantities, principal, authority);
    }
    return offers == null
        ? pricing.calculate(quantities, request.promoCode(), true)
        : pricing.calculate(businessId, quantities, request.promoCode(), authority == StockAuthority.LOCAL, authority);
  }

  private StoredQuote lockQuote(UUID quoteId) {
    if (quoteId == null || quotes == null) {
      return null;
    }
    return quotes.findQuoteForUpdate(quoteId).orElseThrow(OrderQuoteRevalidator::quoteNotFound);
  }

  private UUID persistOrderRecord(
      String idempotencyKey,
      String accessKey,
      String requestHash,
      SyntheticPrincipal principal,
      UUID businessId,
      OrderQuote quote,
      String status,
      String pendingReason) {
    UUID orderId = UUID.randomUUID();
    String accessKeyHash = principal == null ? hash(accessKey) : null;
    UUID ownerSessionId = principal == null ? null : principal.id();
    orders.insertOrder(orderId, accessKeyHash, idempotencyKey, requestHash, ownerSessionId,
        businessId, quote, status, pendingReason);
    quote.lines().forEach(line -> orders.insertLine(orderId, line));
    return orderId;
  }

  private HoldOutcome acquireHoldSafely(UUID businessId, OrderReceipt order) {
    List<HoldItem> items = order.items().stream()
        .map(line -> new HoldItem(line.productId(), line.quantity()))
        .toList();
    try {
      return externalHolds.acquireHold(new HoldRequest(order.orderId(), businessId, items), HOLD_TIMEOUT);
    } catch (RuntimeException exception) {
      return HoldOutcome.pending("EXTERNAL_UNAVAILABLE");
    }
  }

  private OrderResponse applyHoldTransition(StoredOrder stored, HoldOutcome outcome, boolean duplicate) {
    return transactions.execute(status -> {
      UUID orderId = stored.id();
      switch (outcome.status()) {
        case CONFIRMED -> {
          if (orders.updatePendingHold(orderId, stored.version(), "CONFIRMED", null)) {
            OrderReceipt confirmed = orders.findReceipt(orderId).orElseThrow();
            events.append(confirmed);
            logOrderCreated(confirmed);
            return new OrderResponse(confirmed, duplicate);
          }
        }
        case FAILED -> orders.updatePendingHold(orderId, stored.version(), "HOLD_FAILED", outcome.reason());
        case PENDING -> orders.updatePendingHold(orderId, stored.version(), "PENDING_HOLD", outcome.reason());
      }
      return new OrderResponse(orders.findReceipt(orderId).orElseThrow(OrderAccess::orderNotFound), duplicate);
    });
  }

  private OrderResponse reconcilePendingHold(StoredOrder stored, boolean duplicate, boolean canRepeat) {
    OrderReceipt receipt = orders.findReceipt(stored.id()).orElseThrow(OrderAccess::orderNotFound);
    Optional<HoldOutcome> knownOutcome = queryHoldSafely(stored);
    if (knownOutcome.isPresent()) {
      return applyHoldTransition(stored, knownOutcome.get(), duplicate);
    }
    if (canRepeat) {
      return applyHoldTransition(stored, acquireHoldSafely(stored.businessId(), receipt), duplicate);
    }
    return new OrderResponse(receipt, duplicate);
  }

  private Optional<HoldOutcome> queryHoldSafely(StoredOrder stored) {
    try {
      return externalHolds.queryHold(stored.id(), stored.businessId(), HOLD_TIMEOUT);
    } catch (RuntimeException exception) {
      return Optional.of(HoldOutcome.pending("EXTERNAL_UNAVAILABLE"));
    }
  }

  private OrderResponse recoverExistingOrder(StoredOrder existing) {
    if ("PENDING_HOLD".equals(existing.status())) {
      return reconcilePendingHold(existing, true, true);
    }
    return readReceipt(existing);
  }

  private static void logOrderCreated(OrderReceipt order) {
    LOGGER.atInfo()
        .addKeyValue("eventName", "commercehub.order.created")
        .addKeyValue("entityType", "order")
        .addKeyValue("entityIdHash", hash(order.orderId().toString()))
        .addKeyValue("itemCount", order.items().size())
        .addKeyValue("totalMinor", order.totalMinor())
        .addKeyValue("paymentMethod", "SIMULATED")
        .log("Demo order created");
  }
}
