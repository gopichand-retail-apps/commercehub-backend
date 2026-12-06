package com.commercehub.order;

import com.commercehub.api.CommerceException;
import com.commercehub.catalog.ProductCatalogService;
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
import com.commercehub.order.CommerceResponses.QuoteLine;
import com.commercehub.order.CommerceResponses.QuoteResponse;
import com.commercehub.order.OrderRepository.StoredOrder;
import com.commercehub.quotes.QuoteRepository.StoredQuote;
import com.commercehub.quotes.QuoteService;
import com.commercehub.security.SyntheticPrincipal;
import com.commercehub.security.SyntheticRole;
import com.commercehub.security.SyntheticSessionService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class CommerceService {
  private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{8,128}");
  private static final Pattern ACCESS_KEY = Pattern.compile("[A-Za-z0-9_-]{43}");
  private static final Duration HOLD_TIMEOUT = Duration.ofSeconds(2);
  private static final Logger LOGGER = LoggerFactory.getLogger(CommerceService.class);

  private final ProductCatalogService catalog;
  private final DemoPricingService pricing;
  private final OrderRepository orders;
  private final TransactionTemplate transactions;
  private final OrderEventWriter events;
  private final QuoteService quotes;
  private final Clock clock;
  private final OfferRepository offers;
  private final ExternalStockHoldPort externalHolds;

  public CommerceService(
      ProductCatalogService catalog,
      DemoPricingService pricing,
      OrderRepository orders,
      TransactionTemplate transactions,
      OrderEventWriter events,
      QuoteService quotes,
      Clock clock,
      OfferRepository offers,
      Optional<ExternalStockHoldPort> externalHolds) {
    this.catalog = catalog;
    this.pricing = pricing;
    this.orders = orders;
    this.transactions = transactions;
    this.events = events;
    this.quotes = quotes;
    this.clock = clock;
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
      StoredOrder stored = orders.findStoredOrder(placed.order().orderId()).orElseThrow(CommerceService::orderNotFound);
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
      throw orderNotFound();
    }

    StoredOrder stored = orders.findStoredOrder(orderId).orElseThrow(CommerceService::orderNotFound);
    assertOwner(stored, accessKey, principal);
    if ("PENDING_HOLD".equals(stored.status())) {
      return reconcilePendingHold(stored, false, false);
    }
    OrderReceipt receipt = orders.findReceipt(orderId).orElseThrow(CommerceService::orderNotFound);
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
    return new OrderResponse(orders.findReceipt(existing.id()).orElseThrow(CommerceService::orderNotFound), true);
  }

  private OrderQuote resolveOrderQuote(
      CommerceRequests.Order request,
      Map<UUID, Integer> quantities,
      UUID businessId,
      SyntheticPrincipal principal,
      StoredQuote acceptedQuote,
      StockAuthority authority) {
    if (acceptedQuote != null) {
      return revalidateQuoteForOrder(acceptedQuote, request, quantities, principal, authority);
    }
    return offers == null
        ? pricing.calculate(quantities, request.promoCode(), true)
        : pricing.calculate(businessId, quantities, request.promoCode(), authority == StockAuthority.LOCAL, authority);
  }

  private StoredQuote lockQuote(UUID quoteId) {
    if (quoteId == null || quotes == null) {
      return null;
    }
    return quotes.findQuoteForUpdate(quoteId).orElseThrow(CommerceService::quoteNotFound);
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
      return new OrderResponse(orders.findReceipt(orderId).orElseThrow(CommerceService::orderNotFound), duplicate);
    });
  }

  private OrderResponse reconcilePendingHold(StoredOrder stored, boolean duplicate, boolean canRepeat) {
    OrderReceipt receipt = orders.findReceipt(stored.id()).orElseThrow(CommerceService::orderNotFound);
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

  private OrderQuote revalidateQuoteForOrder(
      StoredQuote storedQuote,
      CommerceRequests.Order request,
      Map<UUID, Integer> quantities,
      SyntheticPrincipal principal,
      StockAuthority authority) {
    if (storedQuote.ownerSessionId() != null
        && (principal == null || !principal.id().equals(storedQuote.ownerSessionId()))) {
      throw quoteNotFound();
    }
    if ("CONSUMED".equals(storedQuote.state())) {
      throw new CommerceException(
          HttpStatus.CONFLICT, "QUOTE_ALREADY_USED", "That quote was already used for an order");
    }
    OrderQuote expected = storedQuote.quote();
    if (!matchesQuoteInputs(expected, request, quantities)) {
      throw new CommerceException(
          HttpStatus.CONFLICT, "QUOTE_MISMATCH", "Cart items changed relative to the submitted quote");
    }
    if (!expected.expiresAt().isAfter(clock.instant())) {
      throw new CommerceException(
          HttpStatus.CONFLICT, "QUOTE_EXPIRED", "Your quote expired. Refresh prices before placing the order");
    }

    OrderQuote current = pricing.calculate(
        expected.businessId(), quantities, request.promoCode(), authority == StockAuthority.LOCAL, authority);
    List<Map<String, Object>> changedLines = detectQuoteChanges(expected, current);
    if (!changedLines.isEmpty()) {
      throw new QuoteChangedException(expected.businessId(), changedLines);
    }
    return new OrderQuote(expected.quoteId(), expected.businessId(), expected.expiresAt(), current.lines(),
        current.subtotalMinor(), current.discountMinor(), current.shippingMinor(), current.taxMinor(),
        current.totalMinor(), current.taxBasisPoints(), current.promoCode(), current.currency());
  }

  private static boolean matchesQuoteInputs(
      OrderQuote expected,
      CommerceRequests.Order request,
      Map<UUID, Integer> quantities) {
    UUID requestBusiness = request.businessId() != null
        ? request.businessId()
        : SyntheticSessionService.DEFAULT_BUSINESS_ID;
    if (!requestBusiness.equals(expected.businessId())) {
      return false;
    }
    String normalizedPromo = request.promoCode() == null || request.promoCode().isBlank()
        ? null
        : request.promoCode().trim().toUpperCase(Locale.ROOT);
    if (!Objects.equals(normalizedPromo, expected.promoCode())) {
      return false;
    }
    Map<UUID, Integer> expectedQuantities = new TreeMap<>();
    for (QuoteLine line : expected.lines()) {
      expectedQuantities.put(line.productId(), line.quantity());
    }
    return expectedQuantities.equals(quantities);
  }

  private static List<Map<String, Object>> detectQuoteChanges(OrderQuote expected, OrderQuote current) {
    Map<UUID, QuoteLine> currentByProduct = new LinkedHashMap<>();
    for (QuoteLine line : current.lines()) {
      currentByProduct.put(line.productId(), line);
    }
    List<Map<String, Object>> changed = new ArrayList<>();
    for (QuoteLine prev : expected.lines()) {
      QuoteLine next = currentByProduct.get(prev.productId());
      if (!Objects.equals(prev.priceVersionId(), next.priceVersionId())
          || prev.unitPriceMinor() != next.unitPriceMinor()) {
        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("productId", prev.productId());
        diff.put("previousUnitPriceMinor", prev.unitPriceMinor());
        diff.put("currentUnitPriceMinor", next.unitPriceMinor());
        diff.put("previousPriceVersionId", prev.priceVersionId());
        diff.put("currentPriceVersionId", next.priceVersionId());
        changed.add(diff);
      }
    }
    return changed;
  }

  private OrderResponse recoverExistingOrder(StoredOrder existing) {
    if ("PENDING_HOLD".equals(existing.status())) {
      return reconcilePendingHold(existing, true, true);
    }
    return readReceipt(existing);
  }

  private static void assertMatchingHash(StoredOrder existing, String requestHash, boolean matchedByQuote) {
    if (!existing.requestHash().equals(requestHash)) {
      throw matchedByQuote
          ? new CommerceException(
              HttpStatus.CONFLICT, "QUOTE_MISMATCH", "Cart items changed relative to the submitted quote")
          : new CommerceException(
              HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "That key was used for a different demo order");
    }
  }

  private Map<UUID, Integer> normalizeItems(CommerceRequests.Order request) {
    if (request == null || request.items() == null || request.items().isEmpty()) {
      throw new CommerceException(HttpStatus.BAD_REQUEST, "INVALID_ITEMS", "Add an item before checkout");
    }

    Map<UUID, Integer> quantities = new TreeMap<>();
    request.items().forEach(item -> quantities.merge(item.productId(), item.quantity(), Math::addExact));
    if (quantities.values().stream().anyMatch(quantity -> quantity > 20)) {
      throw new CommerceException(HttpStatus.BAD_REQUEST, "INVALID_QUANTITY", "The quantity limit is 20 per product");
    }
    return quantities;
  }

  private static String requestFingerprint(
      UUID businessId, Map<UUID, Integer> quantities, String promoCode, UUID quoteId) {
    String items = quantities.entrySet().stream()
        .map(item -> item.getKey() + ":" + item.getValue())
        .collect(Collectors.joining(","));
    String promo = promoCode == null ? "" : promoCode.trim().toUpperCase(Locale.ROOT);
    String base = items + "|" + promo;
    if (businessId == null && quoteId == null) {
      return base;
    }
    return base + "|" + (businessId == null ? "" : businessId) + "|" + (quoteId == null ? "" : quoteId);
  }

  private static void validateHeaders(
      String idempotencyKey,
      String accessKey,
      SyntheticPrincipal principal) {
    if (idempotencyKey == null || !IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) {
      throw new CommerceException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "Provide a valid request key");
    }
    requireCustomer(principal);
    if (principal == null && !isAccessKey(accessKey)) {
      throw new CommerceException(
          HttpStatus.BAD_REQUEST,
          "ORDER_ACCESS_KEY_REQUIRED",
          "Refresh checkout and try again");
    }
  }

  private static boolean isAccessKey(String accessKey) {
    return accessKey != null && ACCESS_KEY.matcher(accessKey).matches();
  }

  private static void assertAccessKey(StoredOrder order, String accessKey) {
    byte[] stored = order.accessTokenHash().getBytes(StandardCharsets.US_ASCII);
    byte[] submitted = hash(accessKey).getBytes(StandardCharsets.US_ASCII);
    if (!MessageDigest.isEqual(stored, submitted)) {
      throw orderNotFound();
    }
  }

  private static void assertOwner(
      StoredOrder order,
      String accessKey,
      SyntheticPrincipal principal) {
    if (principal != null) {
      if (!principal.id().equals(order.ownerSessionId())) {
        throw orderNotFound();
      }
      return;
    }
    if (order.ownerSessionId() != null || !isAccessKey(accessKey)) {
      throw orderNotFound();
    }
    assertAccessKey(order, accessKey);
  }

  private static void requireCustomer(SyntheticPrincipal principal) {
    if (principal != null && principal.role() != SyntheticRole.CUSTOMER) {
      throw new CommerceException(
          HttpStatus.FORBIDDEN,
          "ROLE_FORBIDDEN",
          "This demo order workflow is available to the customer role only");
    }
  }

  private static String hash(String value) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
      StringBuilder hexadecimal = new StringBuilder(digest.length * 2);
      for (byte item : digest) {
        hexadecimal.append(String.format("%02x", item));
      }
      return hexadecimal.toString();
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 is unavailable", exception);
    }
  }

  private static CommerceException orderNotFound() {
    return new CommerceException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order was not found");
  }

  private static CommerceException quoteNotFound() {
    return new CommerceException(HttpStatus.NOT_FOUND, "QUOTE_NOT_FOUND", "Quote was not found");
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

  private static final class QuoteChangedException extends RuntimeException {
    private final UUID businessId;
    private final List<Map<String, Object>> changedLines;

    QuoteChangedException(UUID businessId, List<Map<String, Object>> changedLines) {
      this.businessId = businessId;
      this.changedLines = changedLines;
    }

    UUID businessId() {
      return businessId;
    }

    List<Map<String, Object>> changedLines() {
      return changedLines;
    }
  }
}
