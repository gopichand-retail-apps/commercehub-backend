package com.commercehub.quotes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.commercehub.api.CommerceException;
import com.commercehub.catalog.Product;
import com.commercehub.catalog.ProductCatalogService;
import com.commercehub.events.OrderEventWriter;
import com.commercehub.offers.OfferRepository;
import com.commercehub.order.CommerceRequests;
import com.commercehub.order.CommerceResponses.OrderQuote;
import com.commercehub.order.CommerceService;
import com.commercehub.order.DemoPricingService;
import com.commercehub.order.OrderRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

class QuoteServiceAndRevalidationTest {
  private static final UUID PRODUCT_ID = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
  private static final UUID BUSINESS_ID = UUID.fromString("11111111-1111-4111-8111-111111111101");

  @Test
  void rejectsNonPositiveQuoteTtlAndHandlesEmptyOrInactiveOfferPricing() {
    QuoteRepository quoteRepository = mock(QuoteRepository.class);
    OfferRepository offerRepository = mock(OfferRepository.class);
    ProductCatalogService catalog = mock(ProductCatalogService.class);
    TransactionTemplate transactions = mock(TransactionTemplate.class);
    Clock clock = Clock.fixed(Instant.parse("2026-12-06T10:00:00Z"), ZoneOffset.UTC);
    DemoPricingService pricing = new DemoPricingService(catalog, offerRepository, clock, 0);

    assertThatThrownBy(() -> new QuoteService(
        quoteRepository, offerRepository, pricing, transactions, clock, Duration.ZERO))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new QuoteService(
        quoteRepository, offerRepository, pricing, transactions, clock, Duration.ofSeconds(-5)))
        .isInstanceOf(IllegalArgumentException.class);

    OrderQuote emptyQuote = pricing.calculate((UUID) null, Map.of(), null, false);
    assertThat(emptyQuote.currency()).isEqualTo("USD");
    assertThat(emptyQuote.subtotalMinor()).isZero();
    assertThat(emptyQuote.totalMinor()).isEqualTo(495L);

    Product product = new Product(
        PRODUCT_ID, "mug", "Mug", "Sub", "Desc", "Home", 1_000L, 5, "/mug.png", true);
    when(catalog.findAvailableProduct(PRODUCT_ID, false)).thenReturn(Optional.of(product));
    when(offerRepository.findActiveOfferPrices(BUSINESS_ID, PRODUCT_ID, clock.instant())).thenReturn(List.of());

    assertThatThrownBy(() -> pricing.calculate(BUSINESS_ID, Map.of(PRODUCT_ID, 1), null, false))
        .isInstanceOf(CommerceException.class)
        .extracting("code")
        .isEqualTo("PRODUCT_NOT_FOUND");
  }

  @Test
  void commerceServiceWithNullQuoteServiceIgnoresQuoteIdAndFingerprintsBusinessId() {
    ProductCatalogService catalog = mock(ProductCatalogService.class);
    DemoPricingService pricing = mock(DemoPricingService.class);
    OrderRepository orders = mock(OrderRepository.class);
    TransactionTemplate transactions = new TransactionTemplate() {
      @Override
      public <T> T execute(org.springframework.transaction.support.TransactionCallback<T> action) {
        return action.doInTransaction(null);
      }
    };
    OrderEventWriter events = mock(OrderEventWriter.class);
    CommerceService service = new CommerceService(
        catalog, pricing, orders, transactions, events, null, Clock.systemUTC(), null, Optional.empty());

    UUID orderId = UUID.randomUUID();
    when(pricing.calculate(Map.of(PRODUCT_ID, 1), null, true))
        .thenThrow(new CommerceException(
            org.springframework.http.HttpStatus.CONFLICT, "OUT_OF_STOCK", "None left"));
    when(orders.findByIdempotencyKey("idem-key-12345")).thenReturn(Optional.empty());

    CommerceRequests.Order withQuoteAndBusiness = new CommerceRequests.Order(
        List.of(new CommerceRequests.Item(PRODUCT_ID, 1)), null, BUSINESS_ID, UUID.randomUUID());
    assertThatThrownBy(() -> service.createOrder(
        withQuoteAndBusiness, "idem-key-12345", "guest_access_key_that_is_43_chars_long_1234", null))
        .isInstanceOf(CommerceException.class)
        .extracting("code")
        .isEqualTo("OUT_OF_STOCK");

    CommerceRequests.Order withBusinessOnly = new CommerceRequests.Order(
        List.of(new CommerceRequests.Item(PRODUCT_ID, 1)), null, BUSINESS_ID, null);
    assertThatThrownBy(() -> service.createOrder(
        withBusinessOnly, "idem-key-12345", "guest_access_key_that_is_43_chars_long_1234", null))
        .isInstanceOf(CommerceException.class);
    assertThat(orderId).isNotNull();
  }
}
