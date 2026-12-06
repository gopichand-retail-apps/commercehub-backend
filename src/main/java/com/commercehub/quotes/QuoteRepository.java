package com.commercehub.quotes;

import com.commercehub.order.CommerceResponses.OrderQuote;
import com.commercehub.order.CommerceResponses.QuoteLine;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class QuoteRepository {
  private final JdbcTemplate jdbc;

  private final RowMapper<StoredQuoteHeader> headerMapper = (rs, row) -> new StoredQuoteHeader(
      rs.getObject("id", UUID.class),
      rs.getObject("business_id", UUID.class),
      rs.getObject("owner_session_id", UUID.class),
      rs.getString("cart_hash"),
      rs.getString("request_hash"),
      rs.getString("currency"),
      rs.getLong("subtotal_minor"),
      rs.getLong("discount_minor"),
      rs.getLong("shipping_minor"),
      rs.getLong("tax_minor"),
      rs.getLong("total_minor"),
      rs.getInt("tax_basis_points"),
      rs.getString("promo_code"),
      rs.getString("state"),
      rs.getTimestamp("expires_at").toInstant());

  private final RowMapper<QuoteLine> lineMapper = (rs, row) -> new QuoteLine(
      rs.getObject("product_id", UUID.class),
      rs.getObject("offer_id", UUID.class),
      rs.getObject("price_version_id", UUID.class),
      rs.getString("slug"),
      rs.getString("name"),
      rs.getString("image_url"),
      rs.getInt("quantity"),
      rs.getLong("unit_price_minor"),
      rs.getLong("subtotal_minor"),
      rs.getLong("discount_minor"),
      rs.getLong("tax_minor"),
      rs.getLong("line_total_minor"));

  public QuoteRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public Optional<StoredQuote> findReusableQuote(UUID ownerSessionId, String cartHash, Instant now) {
    Timestamp nowTs = Timestamp.from(now);
    List<StoredQuoteHeader> headers = ownerSessionId == null
        ? jdbc.query("""
            SELECT id, business_id, owner_session_id, cart_hash, request_hash, currency,
              subtotal_minor, discount_minor, shipping_minor, tax_minor, total_minor,
              tax_basis_points, promo_code, state, expires_at
            FROM quote
            WHERE owner_session_id IS NULL AND cart_hash = ? AND state = 'ACTIVE' AND expires_at > ?
            ORDER BY created_at DESC LIMIT 1
            """, headerMapper, cartHash, nowTs)
        : jdbc.query("""
            SELECT id, business_id, owner_session_id, cart_hash, request_hash, currency,
              subtotal_minor, discount_minor, shipping_minor, tax_minor, total_minor,
              tax_basis_points, promo_code, state, expires_at
            FROM quote
            WHERE owner_session_id = ? AND cart_hash = ? AND state = 'ACTIVE' AND expires_at > ?
            ORDER BY created_at DESC LIMIT 1
            """, headerMapper, ownerSessionId, cartHash, nowTs);
    if (headers.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(withLines(headers.get(0)));
  }

  public Optional<StoredQuote> findQuoteForUpdate(UUID quoteId) {
    List<StoredQuoteHeader> headers = jdbc.query("""
        SELECT id, business_id, owner_session_id, cart_hash, request_hash, currency,
          subtotal_minor, discount_minor, shipping_minor, tax_minor, total_minor,
          tax_basis_points, promo_code, state, expires_at
        FROM quote
        WHERE id = ?
        FOR UPDATE
        """, headerMapper, quoteId);
    if (headers.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(withLines(headers.get(0)));
  }

  public void insertQuote(
      UUID quoteId,
      UUID ownerSessionId,
      String cartHash,
      String requestHash,
      OrderQuote quote,
      Instant createdAt,
      Instant expiresAt) {
    jdbc.update("""
        INSERT INTO quote (
          id, business_id, owner_session_id, cart_hash, request_hash, currency,
          subtotal_minor, discount_minor, shipping_minor, tax_minor, total_minor,
          tax_basis_points, promo_code, state, created_at, expires_at
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?, ?)
        """, quoteId, quote.businessId(), ownerSessionId, cartHash, requestHash, quote.currency(),
        quote.subtotalMinor(), quote.discountMinor(), quote.shippingMinor(), quote.taxMinor(),
        quote.totalMinor(), quote.taxBasisPoints(), quote.promoCode(),
        Timestamp.from(createdAt), Timestamp.from(expiresAt));

    for (QuoteLine line : quote.lines()) {
      jdbc.update("""
          INSERT INTO quote_line (
            id, quote_id, product_id, offer_id, price_version_id, slug, name, image_url,
            quantity, unit_price_minor, subtotal_minor, discount_minor, tax_minor, line_total_minor
          ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
          """, UUID.randomUUID(), quoteId, line.productId(), line.offerId(), line.priceVersionId(),
          line.slug(), line.name(), line.imageUrl(), line.quantity(), line.unitPriceMinor(),
          line.subtotalMinor(), line.discountMinor(), line.taxMinor(), line.totalMinor());
    }
  }

  public void markConsumed(UUID quoteId) {
    jdbc.update("UPDATE quote SET state = 'CONSUMED' WHERE id = ?", quoteId);
  }

  public int purgeExpiredBatch(Instant now, int batchSize) {
    return jdbc.update("""
        DELETE FROM quote
        WHERE id IN (
          SELECT id FROM quote
          WHERE expires_at <= ? AND state <> 'CONSUMED'
          ORDER BY expires_at ASC
          LIMIT ?
        )
        """, Timestamp.from(now), batchSize);
  }

  private StoredQuote withLines(StoredQuoteHeader header) {
    List<QuoteLine> lines = jdbc.query("""
        SELECT product_id, offer_id, price_version_id, slug, name, image_url, quantity,
          unit_price_minor, subtotal_minor, discount_minor, tax_minor, line_total_minor
        FROM quote_line
        WHERE quote_id = ?
        ORDER BY product_id ASC
        """, lineMapper, header.id());
    OrderQuote orderQuote = new OrderQuote(
        header.id(),
        header.businessId(),
        header.expiresAt(),
        lines,
        header.subtotalMinor(),
        header.discountMinor(),
        header.shippingMinor(),
        header.taxMinor(),
        header.totalMinor(),
        header.taxBasisPoints(),
        header.promoCode(),
        header.currency());
    return new StoredQuote(
        header.ownerSessionId(), header.cartHash(), header.requestHash(), header.state(), orderQuote);
  }

  public record StoredQuote(
      UUID ownerSessionId,
      String cartHash,
      String requestHash,
      String state,
      OrderQuote quote) {}

  private record StoredQuoteHeader(
      UUID id,
      UUID businessId,
      UUID ownerSessionId,
      String cartHash,
      String requestHash,
      String currency,
      long subtotalMinor,
      long discountMinor,
      long shippingMinor,
      long taxMinor,
      long totalMinor,
      int taxBasisPoints,
      String promoCode,
      String state,
      Instant expiresAt) {}
}
