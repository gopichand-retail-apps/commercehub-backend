package com.commercehub.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class V7MigrationTest {
  @Test
  void freshDatabaseInstallsAllSevenMigrations() {
    var source = new DriverManagerDataSource("jdbc:h2:mem:ch03_v7_fresh;MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
    assertThat(Flyway.configure().dataSource(source).load().migrate().migrationsExecuted).isEqualTo(7);
    JdbcTemplate jdbc = new JdbcTemplate(source);
    assertThat(jdbc.queryForObject("SELECT COUNT(quote_id) FROM customer_orders", Long.class)).isZero();
  }

  @Test
  void addsQuoteIdVersionPendingReasonCurrencyAndUniqueQuoteIndex() {
    String url = "jdbc:h2:mem:ch03_v7_test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    DriverManagerDataSource dataSource = new DriverManagerDataSource(url, "sa", "");
    Flyway preV7 = Flyway.configure()
        .dataSource(dataSource)
        .locations("classpath:db/migration")
        .target("6")
        .load();
    preV7.migrate();

    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    UUID preOrderId = UUID.randomUUID();
    jdbc.update("""
        INSERT INTO customer_orders (
          id, access_token_hash, idempotency_key, request_hash, status,
          subtotal_minor, discount_minor, shipping_minor, tax_minor, total_minor,
          tax_basis_points, payment_method
        ) VALUES (?, ?, 'pre-v7-key-1', ?, 'CONFIRMED', 1800, 0, 495, 0, 2295, 0, 'SIMULATED')
        """, preOrderId, "a".repeat(64), "b".repeat(64));

    jdbc.update("""
        INSERT INTO quote (
          id, business_id, cart_hash, request_hash, currency, subtotal_minor, discount_minor,
          shipping_minor, tax_minor, total_minor, tax_basis_points, state, created_at, expires_at
        ) VALUES (?, '11111111-1111-4111-8111-111111111101', ?, ?, 'CAD',
          2600, 0, 495, 0, 3095, 0, 'ACTIVE', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
        """, UUID.randomUUID(), "3".repeat(64), "4".repeat(64));
    List<Map<String, Object>> orderTotalsBefore = totals(jdbc, "customer_orders", "'USD'");
    List<Map<String, Object>> quoteTotalsBefore = totals(jdbc, "quote", "currency");

    Flyway v7 = Flyway.configure()
        .dataSource(dataSource)
        .locations("classpath:db/migration")
        .target("7")
        .load();
    assertThat(v7.migrate().migrationsExecuted).isEqualTo(1);
    assertThat(totals(jdbc, "customer_orders", "currency")).isEqualTo(orderTotalsBefore);
    assertThat(totals(jdbc, "quote", "currency")).isEqualTo(quoteTotalsBefore);

    List<String> cols = jdbc.queryForList("""
        SELECT LOWER(column_name)
        FROM information_schema.columns
        WHERE LOWER(table_name) = 'customer_orders'
        """, String.class);
    assertThat(cols).contains("business_id", "quote_id", "version", "pending_reason", "currency");

    Long preVersion = jdbc.queryForObject(
        "SELECT version FROM customer_orders WHERE id = ?", Long.class, preOrderId);
    String preCurrency = jdbc.queryForObject(
        "SELECT currency FROM customer_orders WHERE id = ?", String.class, preOrderId);
    assertThat(preVersion).isEqualTo(1L);
    assertThat(preCurrency).isEqualTo("USD");

    UUID secondNullOrder = UUID.randomUUID();
    jdbc.update("""
        INSERT INTO customer_orders (
          id, access_token_hash, idempotency_key, request_hash, status,
          subtotal_minor, discount_minor, shipping_minor, tax_minor, total_minor,
          tax_basis_points, payment_method
        ) VALUES (?, ?, 'post-v7-null-quote', ?, 'CONFIRMED', 1800, 0, 495, 0, 2295, 0, 'SIMULATED')
        """, secondNullOrder, "c".repeat(64), "d".repeat(64));

    UUID quoteId = UUID.randomUUID();
    Instant now = Instant.parse("2026-12-06T12:00:00Z");
    jdbc.update("""
        INSERT INTO quote (
          id, business_id, cart_hash, request_hash, currency, subtotal_minor, discount_minor,
          shipping_minor, tax_minor, total_minor, tax_basis_points, state, created_at, expires_at
        ) VALUES (?, '11111111-1111-4111-8111-111111111101', ?, ?, 'USD',
          1800, 0, 495, 0, 2295, 0, 'ACTIVE', ?, ?)
        """, quoteId, "e".repeat(64), "f".repeat(64), Timestamp.from(now), Timestamp.from(now.plusSeconds(900)));

    jdbc.update("""
        INSERT INTO customer_orders (
          id, quote_id, idempotency_key, request_hash, status, subtotal_minor, discount_minor,
          shipping_minor, tax_minor, total_minor, tax_basis_points, payment_method
        ) VALUES (?, ?, 'key-quote-1', ?, 'CONFIRMED', 1800, 0, 495, 0, 2295, 0, 'SIMULATED')
        """, UUID.nameUUIDFromBytes("q1".getBytes(StandardCharsets.UTF_8)), quoteId, "1".repeat(64));

    assertThatThrownBy(() -> jdbc.update("""
        INSERT INTO customer_orders (
          id, quote_id, idempotency_key, request_hash, status, subtotal_minor, discount_minor,
          shipping_minor, tax_minor, total_minor, tax_basis_points, payment_method
        ) VALUES (?, ?, 'key-quote-2', ?, 'CONFIRMED', 1800, 0, 495, 0, 2295, 0, 'SIMULATED')
        """, UUID.randomUUID(), quoteId, "2".repeat(64)))
        .isInstanceOf(DuplicateKeyException.class);
  }

  private static List<Map<String, Object>> totals(JdbcTemplate jdbc, String table, String currency) {
    return jdbc.queryForList("SELECT " + currency + " AS currency_code, COUNT(*) AS row_count,"
        + " SUM(total_minor) AS total_minor FROM " + table + " GROUP BY " + currency + " ORDER BY currency_code");
  }
}
