package com.commercehub.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.commercehub.api.CommerceException;
import com.commercehub.offers.OfferDtos.StockAuthority;
import com.commercehub.order.CommerceResponses.OrderQuote;
import com.commercehub.order.CommerceResponses.QuoteLine;
import com.commercehub.order.OrderQuoteRevalidator.QuoteChangedException;
import com.commercehub.quotes.QuoteRepository.StoredQuote;
import com.commercehub.security.SyntheticSessionService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class OrderQuoteRevalidatorTest {
  private static final UUID BUSINESS = SyntheticSessionService.DEFAULT_BUSINESS_ID;
  private static final UUID PRODUCT = UUID.randomUUID();
  private static final UUID QUOTE = UUID.randomUUID();
  private static final UUID PRICE_VERSION = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-12-06T00:00:00Z");
  private static final Map<UUID, Integer> QUANTITIES = Map.of(PRODUCT, 1);

  @Test
  void blankPromoMatchesAnUnpromotedQuoteButPriceChangesStillRequireReview() {
    var pricing = mock(DemoPricingService.class);
    var revalidator = new OrderQuoteRevalidator(pricing, Clock.fixed(NOW, ZoneOffset.UTC));
    var expected = new StoredQuote(null, "cart", "request", "ACTIVE", quote(1800));
    var order = new CommerceRequests.Order(List.of(new CommerceRequests.Item(PRODUCT, 1)), " ", BUSINESS, QUOTE);
    when(pricing.calculate(BUSINESS, QUANTITIES, " ", true, StockAuthority.LOCAL))
        .thenReturn(quote(1800), quote(1900));

    var accepted = revalidator.revalidate(expected, order, QUANTITIES, null, StockAuthority.LOCAL);
    assertThat(accepted.quoteId()).isEqualTo(QUOTE);
    assertThatThrownBy(() -> revalidator.revalidate(expected, order, QUANTITIES, null, StockAuthority.LOCAL))
        .isInstanceOfSatisfying(QuoteChangedException.class, error ->
            assertThat(error.changedLines()).singleElement().satisfies(line -> {
              assertThat(line).containsEntry("previousUnitPriceMinor", 1800L)
                  .containsEntry("currentUnitPriceMinor", 1900L);
            }));
  }

  @Test
  void anonymousCheckoutCannotReadAnOwnedQuote() {
    var revalidator = new OrderQuoteRevalidator(mock(DemoPricingService.class), Clock.fixed(NOW, ZoneOffset.UTC));
    var owned = new StoredQuote(UUID.randomUUID(), "cart", "request", "ACTIVE", quote(1800));
    var order = new CommerceRequests.Order(List.of(new CommerceRequests.Item(PRODUCT, 1)), null, BUSINESS, QUOTE);

    assertThatThrownBy(() -> revalidator.revalidate(owned, order, QUANTITIES, null, StockAuthority.LOCAL))
        .isInstanceOfSatisfying(CommerceException.class,
            error -> assertThat(error.code()).isEqualTo("QUOTE_NOT_FOUND"));
  }

  @Test
  void anOrderWithoutAnOwnerStillRequiresAValidAccessKey() {
    var order = new OrderRepository.StoredOrder(UUID.randomUUID(), "request", OrderAccess.hash("a".repeat(43)), null);
    assertThatThrownBy(() -> OrderAccess.assertOwner(order, null, null))
        .isInstanceOfSatisfying(CommerceException.class,
            error -> assertThat(error.code()).isEqualTo("ORDER_NOT_FOUND"));
  }

  private static OrderQuote quote(long unitPrice) {
    var line = new QuoteLine(PRODUCT, null, PRICE_VERSION, "coffee", "Coffee", "/coffee.jpg", 1,
        unitPrice, unitPrice, 0, 0, unitPrice);
    return new OrderQuote(QUOTE, BUSINESS, NOW.plus(Duration.ofMinutes(15)), List.of(line),
        unitPrice, 0, 495, 0, unitPrice + 495, 0, null, "USD");
  }
}
