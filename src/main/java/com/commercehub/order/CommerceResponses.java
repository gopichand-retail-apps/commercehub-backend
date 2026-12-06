package com.commercehub.order;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class CommerceResponses {
  private CommerceResponses() {}

  public record QuoteLine(
      UUID productId,
      @JsonInclude(JsonInclude.Include.NON_NULL) UUID offerId,
      @JsonInclude(JsonInclude.Include.NON_NULL) UUID priceVersionId,
      String slug,
      String name,
      String imageUrl,
      int quantity,
      long unitPriceMinor,
      long subtotalMinor,
      long discountMinor,
      long taxMinor,
      long totalMinor) {
    public QuoteLine(
        UUID productId,
        String slug,
        String name,
        String imageUrl,
        int quantity,
        long unitPriceMinor,
        long subtotalMinor,
        long discountMinor,
        long taxMinor,
        long totalMinor) {
      this(productId, null, null, slug, name, imageUrl, quantity,
          unitPriceMinor, subtotalMinor, discountMinor, taxMinor, totalMinor);
    }
  }

  public record OrderQuote(
      @JsonInclude(JsonInclude.Include.NON_NULL) UUID quoteId,
      @JsonInclude(JsonInclude.Include.NON_NULL) UUID businessId,
      @JsonInclude(JsonInclude.Include.NON_NULL) Instant expiresAt,
      List<QuoteLine> lines,
      long subtotalMinor,
      long discountMinor,
      long shippingMinor,
      long taxMinor,
      long totalMinor,
      int taxBasisPoints,
      String promoCode,
      String currency) {
    public OrderQuote(
        List<QuoteLine> lines,
        long subtotalMinor,
        long discountMinor,
        long shippingMinor,
        long taxMinor,
        long totalMinor,
        int taxBasisPoints,
        String promoCode,
        String currency) {
      this(null, null, null, lines, subtotalMinor, discountMinor,
          shippingMinor, taxMinor, totalMinor, taxBasisPoints, promoCode, currency);
    }
  }

  public record QuoteResponse(OrderQuote quote) {}

  public record OrderLine(
      UUID productId,
      String name,
      String imageUrl,
      int quantity,
      long unitPriceMinor,
      long discountMinor,
      long taxMinor,
      long totalMinor) {}

  public record OrderReceipt(
      UUID orderId,
      @JsonInclude(JsonInclude.Include.NON_NULL) UUID quoteId,
      String status,
      @JsonInclude(JsonInclude.Include.NON_NULL) String pendingReason,
      long subtotalMinor,
      long discountMinor,
      long shippingMinor,
      long taxMinor,
      long totalMinor,
      int taxBasisPoints,
      String promoCode,
      String currency,
      List<OrderLine> items,
      Instant createdAt) {
    public OrderReceipt(
        UUID orderId,
        String status,
        long subtotalMinor,
        long discountMinor,
        long shippingMinor,
        long taxMinor,
        long totalMinor,
        int taxBasisPoints,
        String promoCode,
        String currency,
        List<OrderLine> items,
        Instant createdAt) {
      this(orderId, null, status, null, subtotalMinor, discountMinor, shippingMinor,
          taxMinor, totalMinor, taxBasisPoints, promoCode, currency, items, createdAt);
    }
  }

  public record OrderResponse(OrderReceipt order, boolean duplicate) {}
}
