package com.commercehub.catalog;

import com.commercehub.security.SyntheticSessionService;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

@Service
public class ProductCatalogService {
  private static final String PRODUCT_COLUMNS = """
      SELECT p.id, p.slug, o.title AS name, p.subtitle, p.description, p.category,
        pv.unit_price_minor AS price_minor, p.stock_quantity, p.image_url, p.featured
      FROM products p
      JOIN offer o ON o.product_id = p.id
        AND o.business_id = ?
        AND o.state = 'PUBLISHED'
      JOIN price_version pv ON pv.offer_id = o.id
        AND pv.currency = 'USD'
        AND pv.effective_from <= ?
        AND (pv.effective_to IS NULL OR ? < pv.effective_to)
      """;

  private static final String LOCKED_PRODUCT_COLUMNS = """
      SELECT id, slug, name, subtitle, description, category, price_minor,
        stock_quantity, image_url, featured
      FROM products
      """;

  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final RowMapper<Product> productMapper = (result, row) -> new Product(
      result.getObject("id", UUID.class),
      result.getString("slug"),
      result.getString("name"),
      result.getString("subtitle"),
      result.getString("description"),
      result.getString("category"),
      result.getLong("price_minor"),
      result.getInt("stock_quantity"),
      result.getString("image_url"),
      result.getBoolean("featured"));

  @Autowired
  public ProductCatalogService(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  public List<Product> findProducts(String query, String category) {
    Timestamp now = Timestamp.from(clock.instant());
    StringBuilder sql = new StringBuilder(PRODUCT_COLUMNS).append(" WHERE p.available = TRUE");
    List<Object> parameters = new ArrayList<>();
    parameters.add(SyntheticSessionService.DEFAULT_BUSINESS_ID);
    parameters.add(now);
    parameters.add(now);
    appendSearchFilter(sql, parameters, query);
    appendCategoryFilter(sql, parameters, category);
    sql.append(" ORDER BY p.featured DESC, o.title ASC LIMIT 100");
    return jdbc.query(sql.toString(), productMapper, parameters.toArray());
  }

  public Optional<Product> findBySlug(String slug) {
    Timestamp now = Timestamp.from(clock.instant());
    return jdbc.query(PRODUCT_COLUMNS + " WHERE p.slug = ? AND p.available = TRUE",
        productMapper, SyntheticSessionService.DEFAULT_BUSINESS_ID, now, now, slug)
        .stream()
        .findFirst();
  }

  public Optional<Product> findAvailableProduct(UUID id, boolean lockForUpdate) {
    String lockClause = lockForUpdate ? " FOR UPDATE" : "";
    return jdbc.query(
        LOCKED_PRODUCT_COLUMNS + " WHERE id = ? AND available = TRUE" + lockClause,
        productMapper, id).stream().findFirst();
  }

  public Optional<Product> findById(UUID id, boolean lockForUpdate) {
    if (!lockForUpdate) {
      Timestamp now = Timestamp.from(clock.instant());
      return jdbc.query(PRODUCT_COLUMNS + " WHERE p.id = ? AND p.available = TRUE",
          productMapper, SyntheticSessionService.DEFAULT_BUSINESS_ID, now, now, id)
          .stream()
          .findFirst();
    }
    Optional<Product> locked = jdbc.query(
        LOCKED_PRODUCT_COLUMNS + " WHERE id = ? AND available = TRUE FOR UPDATE",
        productMapper, id).stream().findFirst();
    if (locked.isEmpty()) {
      return Optional.empty();
    }
    Timestamp now = Timestamp.from(clock.instant());
    return jdbc.query(PRODUCT_COLUMNS + " WHERE p.id = ? AND p.available = TRUE",
        productMapper, SyntheticSessionService.DEFAULT_BUSINESS_ID, now, now, id)
        .stream()
        .findFirst()
        .map(priced -> new Product(
            priced.id(), priced.slug(), priced.name(), priced.subtitle(),
            priced.description(), priced.category(), priced.priceMinor(),
            locked.get().stockQuantity(), priced.imageUrl(), priced.featured()));
  }

  private static void appendSearchFilter(StringBuilder sql, List<Object> parameters, String query) {
    if (query == null || query.isBlank()) {
      return;
    }

    String pattern = "%" + query.trim().toLowerCase() + "%";
    sql.append(" AND (LOWER(o.title) LIKE ? OR LOWER(p.description) LIKE ? OR LOWER(p.category) LIKE ?)");
    parameters.add(pattern);
    parameters.add(pattern);
    parameters.add(pattern);
  }

  private static void appendCategoryFilter(StringBuilder sql, List<Object> parameters, String category) {
    if (category == null || category.isBlank()) {
      return;
    }

    sql.append(" AND LOWER(p.category) = ?");
    parameters.add(category.trim().toLowerCase());
  }
}
