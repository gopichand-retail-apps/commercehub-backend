package com.commercehub.quotes;

import com.commercehub.api.CommerceException;
import com.commercehub.offers.OfferDtos.BusinessView;
import com.commercehub.offers.OfferRepository;
import com.commercehub.order.CommerceResponses.OrderQuote;
import com.commercehub.order.CommerceResponses.QuoteLine;
import com.commercehub.order.DemoPricingService;
import com.commercehub.quotes.QuoteRepository.StoredQuote;
import com.commercehub.security.SyntheticPrincipal;
import com.commercehub.security.SyntheticSessionService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class QuoteService {
  private static final int PURGE_BATCH_SIZE = 50;

  private final QuoteRepository quotes;
  private final OfferRepository offers;
  private final DemoPricingService pricing;
  private final TransactionTemplate transactions;
  private final Clock clock;
  private final Duration quoteTtl;

  public QuoteService(
      QuoteRepository quotes,
      OfferRepository offers,
      DemoPricingService pricing,
      TransactionTemplate transactions,
      Clock clock,
      @Value("${commercehub.quote-ttl:PT15M}") Duration quoteTtl) {
    if (quoteTtl.isZero() || quoteTtl.isNegative()) {
      throw new IllegalArgumentException("Quote TTL must be positive");
    }
    this.quotes = quotes;
    this.offers = offers;
    this.pricing = pricing;
    this.transactions = transactions;
    this.clock = clock;
    this.quoteTtl = quoteTtl;
  }

  public OrderQuote createOrReuseQuote(
      UUID requestedBusinessId,
      Map<UUID, Integer> quantities,
      String requestedPromoCode,
      SyntheticPrincipal principal) {
    UUID businessId = requestedBusinessId != null
        ? requestedBusinessId
        : SyntheticSessionService.DEFAULT_BUSINESS_ID;
    BusinessView business = offers.findBusinessById(businessId).orElseThrow(
        () -> new CommerceException(HttpStatus.NOT_FOUND, "BUSINESS_NOT_FOUND", "Business was not found"));

    OrderQuote calculated =
        pricing.calculate(businessId, quantities, requestedPromoCode, false, business.stockAuthority());
    UUID ownerSessionId = principal == null ? null : principal.id();
    String cartHash = hash(cartFingerprint(businessId, quantities, calculated.promoCode()));
    String requestHash = hash(pricedFingerprint(businessId, calculated));
    Instant now = clock.instant();

    return transactions.execute(status -> {
      Optional<StoredQuote> reusable = quotes.findReusableQuote(ownerSessionId, cartHash, now);
      if (reusable.isPresent() && reusable.get().requestHash().equals(requestHash)) {
        return reusable.get().quote();
      }
      quotes.purgeExpiredBatch(now, PURGE_BATCH_SIZE);
      UUID quoteId = UUID.randomUUID();
      Instant expiresAt = now.plus(quoteTtl);
      quotes.insertQuote(quoteId, ownerSessionId, cartHash, requestHash, calculated, now, expiresAt);
      return new OrderQuote(
          quoteId,
          businessId,
          expiresAt,
          calculated.lines(),
          calculated.subtotalMinor(),
          calculated.discountMinor(),
          calculated.shippingMinor(),
          calculated.taxMinor(),
          calculated.totalMinor(),
          calculated.taxBasisPoints(),
          calculated.promoCode(),
          calculated.currency());
    });
  }

  public Optional<StoredQuote> findQuoteForUpdate(UUID quoteId) {
    return quotes.findQuoteForUpdate(quoteId);
  }

  public void markConsumed(UUID quoteId) {
    quotes.markConsumed(quoteId);
  }

  private static String cartFingerprint(UUID businessId, Map<UUID, Integer> quantities, String promoCode) {
    String items = quantities.entrySet().stream()
        .map(item -> item.getKey() + ":" + item.getValue())
        .collect(Collectors.joining(","));
    return businessId + "|" + items + "|" + (promoCode == null ? "" : promoCode);
  }

  private static String pricedFingerprint(UUID businessId, OrderQuote quote) {
    String lines = quote.lines().stream()
        .map(QuoteLine::priceVersionId)
        .map(String::valueOf)
        .collect(Collectors.joining(","));
    return businessId + "|" + quote.currency() + "|" + quote.totalMinor() + "|" + quote.taxBasisPoints()
        + "|" + (quote.promoCode() == null ? "" : quote.promoCode()) + "|" + lines;
  }

  private static String hash(String value) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 is unavailable", exception);
    }
  }
}
