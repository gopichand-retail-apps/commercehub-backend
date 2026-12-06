package com.commercehub.order;

import com.commercehub.api.CommerceException;
import com.commercehub.catalog.Product;
import com.commercehub.catalog.ProductCatalogService;
import com.commercehub.offers.OfferDtos.StockAuthority;
import com.commercehub.offers.OfferRepository;
import com.commercehub.offers.OfferRepository.ActiveOfferPrice;
import com.commercehub.order.CommerceResponses.OrderQuote;
import com.commercehub.order.CommerceResponses.QuoteLine;
import com.commercehub.security.SyntheticSessionService;
import java.math.BigInteger;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class DemoPricingService {
  private static final long FREE_SHIPPING_THRESHOLD_MINOR = 7_500;
  private static final long STANDARD_SHIPPING_MINOR = 495;
  private static final int PROMO_DISCOUNT_BASIS_POINTS = 1_000;

  private final ProductCatalogService catalog;
  private final OfferRepository offers;
  private final Clock clock;
  private final int taxBasisPoints;

  public DemoPricingService(ProductCatalogService catalog, int taxBasisPoints) {
    this(catalog, null, Clock.systemUTC(), taxBasisPoints);
  }

  @Autowired
  public DemoPricingService(
      ProductCatalogService catalog,
      OfferRepository offers,
      Clock clock,
      @Value("${commercehub.tax-basis-points:0}") int taxBasisPoints) {
    if (taxBasisPoints < 0 || taxBasisPoints > 10_000) {
      throw new IllegalArgumentException("Demo tax basis points must be between 0 and 10000");
    }
    this.catalog = catalog;
    this.offers = offers;
    this.clock = clock;
    this.taxBasisPoints = taxBasisPoints;
  }

  public OrderQuote calculate(Map<UUID, Integer> quantities, String requestedPromoCode, boolean lockProducts) {
    return calculate(SyntheticSessionService.DEFAULT_BUSINESS_ID, quantities, requestedPromoCode, lockProducts);
  }

  public OrderQuote calculate(
      UUID businessId, Map<UUID, Integer> quantities, String requestedPromoCode, boolean lockProducts) {
    return calculate(businessId, quantities, requestedPromoCode, lockProducts, StockAuthority.LOCAL);
  }

  public OrderQuote calculate(UUID businessId, Map<UUID, Integer> quantities, String requestedPromoCode,
      boolean lockProducts, StockAuthority authority) {
    String promoCode = normalizePromoCode(requestedPromoCode);
    int discountBasisPoints = promoCode == null ? 0 : PROMO_DISCOUNT_BASIS_POINTS;
    UUID effectiveBusinessId = businessId != null ? businessId : SyntheticSessionService.DEFAULT_BUSINESS_ID;
    if (offers == null) {
      return calculateFromCatalog(quantities, promoCode, discountBasisPoints, lockProducts);
    }
    return calculateFromOffers(
        effectiveBusinessId, quantities, promoCode, discountBasisPoints, lockProducts, authority);
  }

  private OrderQuote calculateFromCatalog(
      Map<UUID, Integer> quantities, String promoCode, int discountBasisPoints, boolean lockProducts) {
    List<QuoteLine> lines = new ArrayList<>();
    long subtotalMinor = 0;
    long discountMinor = 0;
    long taxMinor = 0;

    for (Map.Entry<UUID, Integer> entry : quantities.entrySet()) {
      Product product = catalog.findById(entry.getKey(), lockProducts)
          .orElseThrow(DemoPricingService::productNotFound);
      int quantity = entry.getValue();
      assertStock(product, quantity);
      QuoteLine line = buildLine(product, null, null, product.name(), product.priceMinor(),
          quantity, discountBasisPoints);
      subtotalMinor = Math.addExact(subtotalMinor, line.subtotalMinor());
      discountMinor = Math.addExact(discountMinor, line.discountMinor());
      taxMinor = Math.addExact(taxMinor, line.taxMinor());
      lines.add(line);
    }

    return buildQuote(null, lines, subtotalMinor, discountMinor, taxMinor, promoCode, "USD");
  }

  private OrderQuote calculateFromOffers(
      UUID businessId,
      Map<UUID, Integer> quantities,
      String promoCode,
      int discountBasisPoints,
      boolean lockProducts,
      StockAuthority authority) {
    Instant now = clock.instant();
    Map<UUID, ResolvedOfferItem> resolved = new LinkedHashMap<>();
    Set<String> sharedCurrencies = null;

    for (Map.Entry<UUID, Integer> entry : quantities.entrySet()) {
      Product product = catalog.findAvailableProduct(entry.getKey(), lockProducts)
          .orElseThrow(DemoPricingService::productNotFound);
      List<ActiveOfferPrice> activePrices = offers.findActiveOfferPrices(businessId, product.id(), now);
      if (activePrices.isEmpty()) {
        throw productNotFound();
      }
      Map<String, ActiveOfferPrice> byCurrency = new LinkedHashMap<>();
      for (ActiveOfferPrice price : activePrices) {
        byCurrency.putIfAbsent(price.currency(), price);
      }
      if (sharedCurrencies == null) {
        sharedCurrencies = new LinkedHashSet<>(byCurrency.keySet());
      } else {
        sharedCurrencies.retainAll(byCurrency.keySet());
      }
      resolved.put(entry.getKey(), new ResolvedOfferItem(product, entry.getValue(), byCurrency));
    }

    String currency = resolveCurrency(sharedCurrencies);
    List<QuoteLine> lines = new ArrayList<>();
    long subtotalMinor = 0;
    long discountMinor = 0;
    long taxMinor = 0;

    for (ResolvedOfferItem item : resolved.values()) {
      if (authority == StockAuthority.LOCAL) {
        assertStock(item.product(), item.quantity());
      }
      ActiveOfferPrice activePrice = item.pricesByCurrency().get(currency);
      QuoteLine line = buildLine(
          item.product(), activePrice.offerId(), activePrice.priceVersionId(),
          activePrice.title(), activePrice.unitPriceMinor(), item.quantity(), discountBasisPoints);
      subtotalMinor = Math.addExact(subtotalMinor, line.subtotalMinor());
      discountMinor = Math.addExact(discountMinor, line.discountMinor());
      taxMinor = Math.addExact(taxMinor, line.taxMinor());
      lines.add(line);
    }

    return buildQuote(businessId, lines, subtotalMinor, discountMinor, taxMinor, promoCode, currency);
  }

  private String resolveCurrency(Set<String> sharedCurrencies) {
    if (sharedCurrencies == null) {
      return "USD";
    }
    if (sharedCurrencies.isEmpty()) {
      throw new CommerceException(
          HttpStatus.UNPROCESSABLE_ENTITY, "MIXED_CURRENCY", "All items in an order must share one currency");
    }
    return sharedCurrencies.contains("USD") ? "USD" : sharedCurrencies.iterator().next();
  }

  private QuoteLine buildLine(
      Product product,
      UUID offerId,
      UUID priceVersionId,
      String title,
      long unitPriceMinor,
      int quantity,
      int discountBasisPoints) {
    long lineSubtotal = Math.multiplyExact(unitPriceMinor, quantity);
    long lineDiscount = applyBasisPoints(lineSubtotal, discountBasisPoints);
    long lineTax = applyBasisPoints(lineSubtotal - lineDiscount, taxBasisPoints);
    long lineTotal = Math.addExact(lineSubtotal - lineDiscount, lineTax);
    return new QuoteLine(product.id(), offerId, priceVersionId, product.slug(), title, product.imageUrl(),
        quantity, unitPriceMinor, lineSubtotal, lineDiscount, lineTax, lineTotal);
  }

  private OrderQuote buildQuote(
      UUID businessId,
      List<QuoteLine> lines,
      long subtotalMinor,
      long discountMinor,
      long taxMinor,
      String promoCode,
      String currency) {
    long discountedSubtotal = subtotalMinor - discountMinor;
    long shippingMinor = discountedSubtotal >= FREE_SHIPPING_THRESHOLD_MINOR ? 0 : STANDARD_SHIPPING_MINOR;
    long totalMinor = Math.addExact(Math.addExact(discountedSubtotal, taxMinor), shippingMinor);
    return new OrderQuote(null, businessId, null, lines, subtotalMinor, discountMinor,
        shippingMinor, taxMinor, totalMinor, taxBasisPoints, promoCode, currency);
  }

  private static void assertStock(Product product, int quantity) {
    if (product.stockQuantity() < quantity) {
      throw new CommerceException(
          HttpStatus.CONFLICT, "INSUFFICIENT_STOCK", product.name() + " is no longer available in that quantity");
    }
  }

  private static CommerceException productNotFound() {
    return new CommerceException(HttpStatus.NOT_FOUND, "PRODUCT_NOT_FOUND", "A product is no longer available");
  }

  private static String normalizePromoCode(String requestedPromoCode) {
    if (requestedPromoCode == null || requestedPromoCode.isBlank()) {
      return null;
    }

    String normalized = requestedPromoCode.trim().toUpperCase(Locale.ROOT);
    if (!normalized.equals("HELLO10")) {
      throw new CommerceException(HttpStatus.BAD_REQUEST, "PROMO_CODE_INVALID", "That demo code is not available");
    }
    return normalized;
  }

  private static long applyBasisPoints(long amountMinor, int basisPoints) {
    BigInteger numerator = BigInteger.valueOf(amountMinor)
        .multiply(BigInteger.valueOf(basisPoints))
        .add(BigInteger.valueOf(5_000));
    return numerator.divide(BigInteger.valueOf(10_000)).longValueExact();
  }

  private record ResolvedOfferItem(
      Product product, int quantity, Map<String, ActiveOfferPrice> pricesByCurrency) {}
}
