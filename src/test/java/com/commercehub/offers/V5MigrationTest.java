package com.commercehub.offers;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

class V5MigrationTest {
  @Test
  void appliesV5OnEmptyDatabaseAndUpgradeFromV4PreservingTotalsAndCounts() throws Exception {
    String emptyUrl = "jdbc:h2:mem:v5_empty_" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    Flyway.configure()
        .dataSource(emptyUrl, "sa", "")
        .locations("classpath:db/migration")
        .target("5")
        .load()
        .migrate();

    try (Connection conn = DriverManager.getConnection(emptyUrl, "sa", "");
         Statement st = conn.createStatement()) {
      try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM business")) {
        rs.next();
        assertThat(rs.getInt(1)).isEqualTo(2);
      }
      try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM offer")) {
        rs.next();
        assertThat(rs.getInt(1)).isZero();
      }
    }

    String upgradeUrl = "jdbc:h2:mem:v5_upgrade_" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    Flyway v4Flyway = Flyway.configure()
        .dataSource(upgradeUrl, "sa", "")
        .locations("classpath:db/migration")
        .target("4")
        .load();
    v4Flyway.migrate();

    UUID prodA = UUID.randomUUID();
    UUID prodB = UUID.randomUUID();
    try (Connection conn = DriverManager.getConnection(upgradeUrl, "sa", "");
         PreparedStatement insert = conn.prepareStatement("""
             INSERT INTO products (
               id, slug, name, subtitle, description, category,
               price_minor, stock_quantity, image_url, available, featured
             ) VALUES (?, ?, ?, 'Sub', 'Desc', 'Pantry', ?, 5, '/products/a.jpg', ?, TRUE)
             """)) {
      insert.setObject(1, prodA);
      insert.setString(2, "synth-a");
      insert.setString(3, "Synthetic A");
      insert.setLong(4, 1800L);
      insert.setBoolean(5, true);
      insert.executeUpdate();

      insert.setObject(1, prodB);
      insert.setString(2, "synth-b");
      insert.setString(3, "Synthetic B");
      insert.setLong(4, 2450L);
      insert.setBoolean(5, false);
      insert.executeUpdate();
    }

    long expectedTotalAvailable;
    int expectedCountAll;
    try (Connection conn = DriverManager.getConnection(upgradeUrl, "sa", "");
         Statement st = conn.createStatement()) {
      try (ResultSet rs = st.executeQuery(
          "SELECT COALESCE(SUM(price_minor), 0) FROM products WHERE available = TRUE")) {
        rs.next();
        expectedTotalAvailable = rs.getLong(1);
      }
      try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM products")) {
        rs.next();
        expectedCountAll = rs.getInt(1);
      }
    }

    Flyway.configure()
        .dataSource(upgradeUrl, "sa", "")
        .locations("classpath:db/migration")
        .target("5")
        .load()
        .migrate();

    try (Connection conn = DriverManager.getConnection(upgradeUrl, "sa", "");
         Statement st = conn.createStatement()) {
      try (ResultSet rs = st.executeQuery("""
          SELECT pv.currency, COUNT(*), SUM(pv.unit_price_minor)
          FROM price_version pv
          JOIN offer o ON o.id = pv.offer_id
          WHERE o.state = 'PUBLISHED' AND pv.effective_to IS NULL
          GROUP BY pv.currency
          """)) {
        assertThat(rs.next()).isTrue();
        assertThat(rs.getString(1)).isEqualTo("USD");
        assertThat(rs.getInt(2)).isEqualTo(1);
        assertThat(rs.getBigDecimal(3)).isEqualByComparingTo(BigDecimal.valueOf(expectedTotalAvailable));
      }
      try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM offer")) {
        rs.next();
        assertThat(rs.getInt(1)).isEqualTo(expectedCountAll);
      }
    }
  }
}
