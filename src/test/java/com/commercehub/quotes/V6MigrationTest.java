package com.commercehub.quotes;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

class V6MigrationTest {
  @Test
  void appliesV6OnEmptyDatabaseAndUpgradeFromV5PreservingOfferTotals() throws Exception {
    String emptyUrl = "jdbc:h2:mem:v6_empty_" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    Flyway.configure()
        .dataSource(emptyUrl, "sa", "")
        .locations("classpath:db/migration")
        .target("6")
        .load()
        .migrate();

    try (Connection conn = DriverManager.getConnection(emptyUrl, "sa", "");
         Statement st = conn.createStatement()) {
      try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM quote")) {
        rs.next();
        assertThat(rs.getInt(1)).isZero();
      }
      try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM quote_line")) {
        rs.next();
        assertThat(rs.getInt(1)).isZero();
      }
    }

    String upgradeUrl = "jdbc:h2:mem:v6_upgrade_" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    Flyway.configure()
        .dataSource(upgradeUrl, "sa", "")
        .locations("classpath:db/migration")
        .target("5")
        .load()
        .migrate();

    try (Connection conn = DriverManager.getConnection(upgradeUrl, "sa", "");
         Statement st = conn.createStatement()) {
      st.executeUpdate("""
          INSERT INTO products (
            id, slug, name, subtitle, description, category,
            price_minor, stock_quantity, image_url, available, featured
          ) VALUES (
            '2f611742-c6b9-3aba-856f-c32761861692', 'daybreak-coffee', 'Daybreak Coffee',
            'Sub', 'Desc', 'Pantry', 1800, 10, '/products/daybreak-coffee.jpg', TRUE, TRUE
          )
          """);
      st.executeUpdate("""
          INSERT INTO offer (id, business_id, product_id, sku, title, state, version)
          VALUES (
            '2f611742-c6b9-3aba-856f-c32761861692',
            '11111111-1111-4111-8111-111111111101',
            '2f611742-c6b9-3aba-856f-c32761861692',
            'daybreak-coffee', 'Daybreak Coffee', 'PUBLISHED', 1
          )
          """);
      st.executeUpdate("""
          INSERT INTO price_version (id, offer_id, currency, unit_price_minor, effective_from)
          VALUES (
            '2f611742-c6b9-3aba-856f-c32761861692',
            '2f611742-c6b9-3aba-856f-c32761861692',
            'USD', 1800, CURRENT_TIMESTAMP
          )
          """);
    }

    Flyway.configure()
        .dataSource(upgradeUrl, "sa", "")
        .locations("classpath:db/migration")
        .target("6")
        .load()
        .migrate();

    try (Connection conn = DriverManager.getConnection(upgradeUrl, "sa", "");
         Statement st = conn.createStatement()) {
      try (ResultSet rs = st.executeQuery("SELECT COUNT(*), SUM(unit_price_minor) FROM price_version")) {
        rs.next();
        assertThat(rs.getInt(1)).isEqualTo(1);
        assertThat(rs.getLong(2)).isEqualTo(1800L);
      }
      try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM quote")) {
        rs.next();
        assertThat(rs.getInt(1)).isZero();
      }
    }
  }
}
