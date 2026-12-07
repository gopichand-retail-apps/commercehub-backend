package com.commercehub.order;

import com.commercehub.api.CommerceException;
import com.commercehub.offers.OfferDtos.StockAuthority;
import com.commercehub.order.CommerceResponses.OrderQuote;
import com.commercehub.order.CommerceResponses.QuoteLine;
import com.commercehub.quotes.QuoteRepository.StoredQuote;
import com.commercehub.security.SyntheticPrincipal;
import com.commercehub.security.SyntheticSessionService;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.http.HttpStatus;

final class OrderQuoteRevalidator {
  private final DemoPricingService pricing;
  private final Clock clock;

  OrderQuoteRevalidator(DemoPricingService pricing, Clock clock) {
    this.pricing = pricing;
    this.clock = clock;
  }

  OrderQuote revalidate(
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

  static CommerceException quoteNotFound() {
    return new CommerceException(HttpStatus.NOT_FOUND, "QUOTE_NOT_FOUND", "Quote was not found");
  }

  static final class QuoteChangedException extends RuntimeException {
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
