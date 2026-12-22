package com.commercehub.offers;

import com.commercehub.offers.OfferDtos.BusinessView;
import com.commercehub.offers.OfferDtos.OfferState;
import com.commercehub.offers.OfferDtos.PriceVersionView;
import com.commercehub.offers.OfferDtos.PublishedOfferView;
import com.commercehub.offers.OfferDtos.StockAuthority;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class OfferRepository {
  private final JdbcTemplate jdbc;

  private final RowMapper<BusinessView> businessMapper = (rs, row) -> new BusinessView(
      rs.getObject("id", UUID.class),
      rs.getString("slug"),
      rs.getString("name"),
      StockAuthority.valueOf(rs.getString("stock_authority")));

  private final RowMapper<StoredOffer> storedOfferMapper = (rs, row) -> new StoredOffer(
      rs.getObject("id", UUID.class),
      rs.getObject("business_id", UUID.class),
      rs.getObject("product_id", UUID.class),
      rs.getString("sku"),
      rs.getString("title"),
      OfferState.valueOf(rs.getString("state")),
      rs.getLong("version"));

  private final RowMapper<PriceVersionView> priceVersionMapper = (rs, row) -> {
    Timestamp endTs = rs.getTimestamp("effective_to");
    return new PriceVersionView(
        rs.getObject("id", UUID.class),
        rs.getString("currency"),
        rs.getLong("unit_price_minor"),
        rs.getTimestamp("effective_from").toInstant(),
        endTs == null ? null : endTs.toInstant());
  };

  public OfferRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public List<BusinessView> findBusinesses() {
    return jdbc.query(
        "SELECT id, slug, name, stock_authority FROM business ORDER BY slug ASC",
        businessMapper);
  }

  public Optional<BusinessView> findBusinessById(UUID businessId) {
    return jdbc.query(
        "SELECT id, slug, name, stock_authority FROM business WHERE id = ?",
        businessMapper, businessId).stream().findFirst();
  }

  public boolean productExists(UUID productId) {
    return !jdbc.query(
        "SELECT 1 FROM products WHERE id = ?",
        (rs, row) -> 1, productId).isEmpty();
  }

  public Optional<StoredOffer> findOfferById(UUID offerId) {
    return jdbc.query("""
        SELECT id, business_id, product_id, sku, title, state, version
        FROM offer
        WHERE id = ?
        """, storedOfferMapper, offerId).stream().findFirst();
  }

  public Optional<StoredOffer> findOfferForUpdate(UUID offerId) {
    return jdbc.query("""
        SELECT id, business_id, product_id, sku, title, state, version
        FROM offer
        WHERE id = ?
        FOR UPDATE
        """, storedOfferMapper, offerId).stream().findFirst();
  }

  public List<StoredOffer> findOffersByBusiness(UUID businessId) {
    return jdbc.query("""
        SELECT id, business_id, product_id, sku, title, state, version
        FROM offer
        WHERE business_id = ?
        ORDER BY sku ASC
        """, storedOfferMapper, businessId);
  }

  public List<PublishedOfferView> findPublishedOffers(UUID businessId, Instant now) {
    Timestamp nowTs = Timestamp.from(now);
    return jdbc.query("""
        SELECT o.id, o.business_id, o.product_id, o.sku, o.title, o.state, o.version,
          pv.id AS price_version_id, pv.currency, pv.unit_price_minor,
          pv.effective_from, pv.effective_to, p.stock_quantity
        FROM offer o
        JOIN price_version pv ON pv.offer_id = o.id
          AND pv.effective_from <= ?
          AND (pv.effective_to IS NULL OR ? < pv.effective_to)
        LEFT JOIN products p ON p.id = o.product_id
        WHERE o.business_id = ? AND o.state = 'PUBLISHED'
        ORDER BY o.sku ASC, pv.effective_from DESC
        """, (rs, row) -> {
      Timestamp endTs = rs.getTimestamp("effective_to");
      Integer stock = rs.getObject("stock_quantity", Integer.class);
      return new PublishedOfferView(
          rs.getObject("id", UUID.class),
          rs.getObject("business_id", UUID.class),
          rs.getObject("product_id", UUID.class),
          rs.getString("sku"),
          rs.getString("title"),
          OfferState.valueOf(rs.getString("state")),
          rs.getLong("version"),
          rs.getObject("price_version_id", UUID.class),
          rs.getString("currency"),
          rs.getLong("unit_price_minor"),
          rs.getTimestamp("effective_from").toInstant(),
          endTs == null ? null : endTs.toInstant(),
          stock);
    }, nowTs, nowTs, businessId);
  }

  public List<PriceVersionView> findPriceVersions(UUID offerId) {
    return jdbc.query("""
        SELECT id, currency, unit_price_minor, effective_from, effective_to
        FROM price_version
        WHERE offer_id = ?
        ORDER BY effective_from ASC
        """, priceVersionMapper, offerId);
  }

  public List<PriceVersionView> findPriceVersionsByCurrency(UUID offerId, String currency) {
    return jdbc.query("""
        SELECT id, currency, unit_price_minor, effective_from, effective_to
        FROM price_version
        WHERE offer_id = ? AND currency = ?
        ORDER BY effective_from ASC
        """, priceVersionMapper, offerId, currency);
  }

  public Optional<PriceVersionView> findPriceVersion(UUID offerId, UUID priceVersionId) {
    return jdbc.query("""
        SELECT id, currency, unit_price_minor, effective_from, effective_to
        FROM price_version
        WHERE offer_id = ? AND id = ?
        """, priceVersionMapper, offerId, priceVersionId).stream().findFirst();
  }

  public void insertOffer(
      UUID id, UUID businessId, UUID productId, String sku, String title, OfferState state, long version) {
    jdbc.update("""
        INSERT INTO offer (id, business_id, product_id, sku, title, state, version)
        VALUES (?, ?, ?, ?, ?, ?, ?)
        """, id, businessId, productId, sku, title, state.name(), version);
  }

  public void updateOfferDetails(
      UUID id, UUID productId, String sku, String title, long newVersion, Instant updatedAt) {
    jdbc.update("""
        UPDATE offer
        SET product_id = ?, sku = ?, title = ?, version = ?, updated_at = ?
        WHERE id = ?
        """, productId, sku, title, newVersion, Timestamp.from(updatedAt), id);
  }

  public void updateOfferStateAndVersion(UUID id, OfferState state, long newVersion, Instant updatedAt) {
    jdbc.update("""
        UPDATE offer
        SET state = ?, version = ?, updated_at = ?
        WHERE id = ?
        """, state.name(), newVersion, Timestamp.from(updatedAt), id);
  }

  public void bumpOfferVersion(UUID id, long newVersion, Instant updatedAt) {
    jdbc.update("""
        UPDATE offer
        SET version = ?, updated_at = ?
        WHERE id = ?
        """, newVersion, Timestamp.from(updatedAt), id);
  }

  public void insertPriceVersion(
      UUID id, UUID offerId, String currency, long unitPriceMinor, Instant effectiveFrom, Instant effectiveTo) {
    Timestamp endTs = effectiveTo == null ? null : Timestamp.from(effectiveTo);
    jdbc.update("""
        INSERT INTO price_version (id, offer_id, currency, unit_price_minor, effective_from, effective_to)
        VALUES (?, ?, ?, ?, ?, ?)
        """, id, offerId, currency, unitPriceMinor, Timestamp.from(effectiveFrom), endTs);
  }

  public void closePriceVersion(UUID priceVersionId, Instant effectiveTo) {
    jdbc.update("""
        UPDATE price_version
        SET effective_to = ?
        WHERE id = ? AND effective_to IS NULL
        """, Timestamp.from(effectiveTo), priceVersionId);
  }

  public record ActiveOfferPrice(
      UUID offerId,
      UUID priceVersionId,
      String title,
      String currency,
      long unitPriceMinor) {}

  public List<ActiveOfferPrice> findActiveOfferPrices(UUID businessId, UUID productId, Instant now) {
    Timestamp nowTs = Timestamp.from(now);
    return jdbc.query("""
        SELECT o.id AS offer_id, pv.id AS price_version_id, o.title, pv.currency, pv.unit_price_minor
        FROM offer o
        JOIN price_version pv ON pv.offer_id = o.id
          AND pv.effective_from <= ?
          AND (pv.effective_to IS NULL OR ? < pv.effective_to)
        WHERE o.business_id = ? AND o.product_id = ? AND o.state = 'PUBLISHED'
        ORDER BY pv.currency ASC, pv.effective_from DESC
        """, (rs, row) -> new ActiveOfferPrice(
        rs.getObject("offer_id", UUID.class),
        rs.getObject("price_version_id", UUID.class),
        rs.getString("title"),
        rs.getString("currency"),
        rs.getLong("unit_price_minor")), nowTs, nowTs, businessId, productId);
  }

  public record StoredOffer(
      UUID id,
      UUID businessId,
      UUID productId,
      String sku,
      String title,
      OfferState state,
      long version) {}
}
