package com.commercehub.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commercehub.CommerceHubApplication;
import com.commercehub.inventory.ExternalStockHoldPort.HoldOutcome;
import com.commercehub.inventory.ExternalStockHoldPort.HoldRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.Optional;
import java.util.Map;
import java.util.UUID;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class ExternalStockHoldTest {
  private static final UUID EXTERNAL_BUSINESS_ID = UUID.fromString("11111111-1111-4111-8111-111111111102");
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final HttpClient HTTP = HttpClient.newHttpClient();

  @TestConfiguration
  static class FixtureHoldConfig {
    @Bean
    FixtureHoldAdapter externalStockHoldPort() {
      return new FixtureHoldAdapter();
    }
  }

  static class FixtureHoldAdapter implements ExternalStockHoldPort {
    private final AtomicInteger acquireCalls = new AtomicInteger();
    private final AtomicInteger queryCalls = new AtomicInteger();
    private final Map<UUID, HoldOutcome> state = new ConcurrentHashMap<>();
    private volatile boolean transactionOpenDuringHoldCall;
    private volatile boolean queryUnavailable;
    private volatile boolean acquireUnavailable;
    private volatile CountDownLatch overlappingQueries;
    private volatile HoldOutcome defaultOutcome = HoldOutcome.pending("EXTERNAL_TIMEOUT");

    @Override
    public HoldOutcome acquireHold(HoldRequest request, Duration timeout) {
      acquireCalls.incrementAndGet();
      if (TransactionSynchronizationManager.isActualTransactionActive()) {
        transactionOpenDuringHoldCall = true;
      }
      assertThat(timeout).isEqualTo(Duration.ofSeconds(2));
      if (acquireUnavailable) {
        throw new IllegalStateException("fixture unavailable");
      }
      return state.computeIfAbsent(request.orderId(), id -> defaultOutcome);
    }

    @Override
    public Optional<HoldOutcome> queryHold(UUID orderId, UUID businessId, Duration timeout) {
      queryCalls.incrementAndGet();
      if (TransactionSynchronizationManager.isActualTransactionActive()) {
        transactionOpenDuringHoldCall = true;
      }
      assertThat(timeout).isEqualTo(Duration.ofSeconds(2));
      if (queryUnavailable) {
        throw new IllegalStateException("fixture unavailable");
      }
      var latch = overlappingQueries;
      if (latch != null) {
        latch.countDown();
        try {
          assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new AssertionError("Fixture interrupted", interrupted);
        }
      }
      return Optional.ofNullable(state.get(orderId));
    }

    void clearState(UUID orderId) {
      state.remove(orderId);
    }

    void setState(UUID orderId, HoldOutcome outcome) {
      state.put(orderId, outcome);
    }

    void setDefaultOutcome(HoldOutcome outcome) {
      this.defaultOutcome = outcome;
    }
  }

  @Test
  void failsClosedOnStartupWhenExternalAuthorityBusinessHasNoHoldPortBean() throws Exception {
    String dbUrl = "jdbc:h2:mem:ch03_fail_closed;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    try (var conn = DriverManager.getConnection(dbUrl, "sa", "")) {
      Flyway.configure().dataSource(dbUrl, "sa", "").locations("classpath:db/migration").load().migrate();
      try (var stmt = conn.prepareStatement(
          "UPDATE business SET stock_authority = 'EXTERNAL' WHERE id = ?")) {
        stmt.setObject(1, EXTERNAL_BUSINESS_ID);
        stmt.executeUpdate();
      }
    }

    assertThatThrownBy(() -> new SpringApplicationBuilder(CommerceHubApplication.class)
        .profiles("test")
        .run("--server.port=0", "--spring.datasource.url=" + dbUrl)
        .close())
        .hasRootCauseMessage(
            "Businesses configured with EXTERNAL stock authority require an ExternalStockHoldPort bean");
  }

  @Test
  void managesPendingHoldQueryBeforeRepeatConfirmationFailureAndLocalAuthoritySeparation() throws Exception {
    String dbUrl = "jdbc:h2:mem:ch03_external_hold;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    Flyway.configure().dataSource(dbUrl, "sa", "").load().migrate();
    new JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(dbUrl, "sa", ""))
        .update("UPDATE business SET stock_authority = 'EXTERNAL' WHERE id = ?", EXTERNAL_BUSINESS_ID);
    try (ConfigurableApplicationContext context = new SpringApplicationBuilder(
        CommerceHubApplication.class, FixtureHoldConfig.class)
        .profiles("test")
        .run("--server.port=0", "--spring.datasource.url=" + dbUrl,
            "--commercehub.events.enabled=true", "--commercehub.events.workers-enabled=false")) {
      JdbcTemplate jdbc = new JdbcTemplate(context.getBean(DataSource.class));

      int port = context.getEnvironment().getProperty("local.server.port", Integer.class, 0);
      String baseUrl = "http://127.0.0.1:" + port;
      FixtureHoldAdapter adapter = context.getBean(FixtureHoldAdapter.class);

      String merchantToken = createSession(baseUrl, "MERCHANT", EXTERNAL_BUSINESS_ID);
      String customerToken = createSession(baseUrl, "CUSTOMER", EXTERNAL_BUSINESS_ID);
      UUID productId = UUID.fromString(
          JSON.readTree(get(baseUrl + "/api/v1/products/daybreak-coffee").body()).path("id").asText());
      Integer stockBefore = jdbc.queryForObject(
          "SELECT stock_quantity FROM products WHERE id = ?", Integer.class, productId);

      UUID offerId = UUID.randomUUID();
      String draftBody = "{\"sku\":\"HG-COFFEE\",\"title\":\"Harbor Coffee\",\"productId\":\"" + productId
          + "\",\"currency\":\"USD\",\"unitPriceMinor\":1950,"
          + "\"effectiveFrom\":\"2026-01-01T00:00:00Z\",\"effectiveTo\":null}";
      assertThat(put(baseUrl + "/api/v2/offers/" + offerId, merchantToken, draftBody).statusCode()).isEqualTo(201);
      assertThat(post(baseUrl + "/api/v2/offers/" + offerId + "/publish", merchantToken, null, "{}")
          .statusCode()).isEqualTo(200);

      String quoteId1 = JSON.readTree(post(baseUrl + "/api/v2/quotes", customerToken, null,
          "{\"businessId\":\"" + EXTERNAL_BUSINESS_ID + "\",\"items\":[{\"productId\":\"" + productId
              + "\",\"quantity\":1}]}").body()).path("quote").path("quoteId").asText();

      String idem1 = "ext-hold-" + UUID.randomUUID();
      String orderBody1 = "{\"businessId\":\"" + EXTERNAL_BUSINESS_ID + "\",\"quoteId\":\"" + quoteId1
          + "\",\"items\":[{\"productId\":\"" + productId + "\",\"quantity\":1}]}";
      HttpResponse<String> pendingRes = post(baseUrl + "/api/v1/orders", customerToken, idem1, orderBody1);
      assertThat(pendingRes.statusCode()).isEqualTo(202);
      assertThat(pendingRes.headers().firstValue("Cache-Control")).contains("no-store");
      JsonNode pendingOrder = JSON.readTree(pendingRes.body()).path("order");
      UUID orderId1 = UUID.fromString(pendingOrder.path("orderId").asText());
      assertThat(pendingOrder.path("status").asText()).isEqualTo("PENDING_HOLD");
      assertThat(pendingOrder.path("pendingReason").asText()).isEqualTo("EXTERNAL_TIMEOUT");
      assertThat(pendingRes.headers().firstValue("Location")).contains("/api/v1/orders/" + orderId1);
      assertThat(adapter.transactionOpenDuringHoldCall).isFalse();
      assertThat(jdbc.queryForObject("SELECT stock_quantity FROM products WHERE id = ?", Integer.class, productId))
          .isEqualTo(stockBefore);
      assertThat(count(jdbc, "outbox_event")).isZero();

      adapter.clearState(orderId1);
      HttpResponse<String> pendingRead = getAuth(baseUrl + "/api/v1/orders/" + orderId1, customerToken);
      assertThat(JSON.readTree(pendingRead.body()).path("order").path("status").asText()).isEqualTo("PENDING_HOLD");
      assertThat(adapter.acquireCalls.get()).isEqualTo(1);
      adapter.queryUnavailable = true;
      HttpResponse<String> uncertain = post(baseUrl + "/api/v1/orders", customerToken, idem1, orderBody1);
      assertThat(uncertain.statusCode()).isEqualTo(202);
      assertThat(adapter.acquireCalls.get()).isEqualTo(1);
      adapter.queryUnavailable = false;
      adapter.setDefaultOutcome(HoldOutcome.confirmed());
      HttpResponse<String> confirmedRes = post(baseUrl + "/api/v1/orders", customerToken, idem1, orderBody1);
      assertThat(confirmedRes.statusCode()).isEqualTo(200);
      assertThat(JSON.readTree(confirmedRes.body()).path("order").path("status").asText()).isEqualTo("CONFIRMED");
      assertThat(adapter.acquireCalls.get()).isEqualTo(2);
      assertThat(JSON.readTree(confirmedRes.body()).path("order").path("orderId").asText())
          .isEqualTo(orderId1.toString());
      assertThat(adapter.queryCalls.get()).isEqualTo(3);
      assertThat(count(jdbc, "outbox_event")).isEqualTo(1L);
      assertThat(jdbc.queryForObject("SELECT stock_quantity FROM products WHERE id = ?", Integer.class, productId))
          .isEqualTo(stockBefore);

      HttpResponse<String> getAgain = getAuth(baseUrl + "/api/v1/orders/" + orderId1, customerToken);
      assertThat(getAgain.statusCode()).isEqualTo(200);
      assertThat(count(jdbc, "outbox_event")).isEqualTo(1L);

      adapter.setDefaultOutcome(HoldOutcome.pending("EXTERNAL_TIMEOUT"));
      String quoteId2 = JSON.readTree(post(baseUrl + "/api/v2/quotes", customerToken, null,
          "{\"businessId\":\"" + EXTERNAL_BUSINESS_ID + "\",\"items\":[{\"productId\":\"" + productId
              + "\",\"quantity\":1}]}").body()).path("quote").path("quoteId").asText();
      String orderBody2 = "{\"businessId\":\"" + EXTERNAL_BUSINESS_ID + "\",\"quoteId\":\"" + quoteId2
          + "\",\"items\":[{\"productId\":\"" + productId + "\",\"quantity\":1}]}";
      HttpResponse<String> pendingRes2 = post(
          baseUrl + "/api/v1/orders", customerToken, "ext-fail-" + UUID.randomUUID(), orderBody2);
      assertThat(pendingRes2.statusCode()).isEqualTo(202);
      UUID orderId2 = UUID.fromString(JSON.readTree(pendingRes2.body()).path("order").path("orderId").asText());

      adapter.setState(orderId2, HoldOutcome.failed("INSUFFICIENT_EXTERNAL_STOCK"));
      HttpResponse<String> failedRes = getAuth(baseUrl + "/api/v1/orders/" + orderId2, customerToken);
      assertThat(failedRes.statusCode()).isEqualTo(200);
      JsonNode failedJson = JSON.readTree(failedRes.body()).path("order");
      assertThat(failedJson.path("status").asText()).isEqualTo("HOLD_FAILED");
      assertThat(failedJson.path("pendingReason").asText()).isEqualTo("INSUFFICIENT_EXTERNAL_STOCK");
      assertThat(count(jdbc, "outbox_event")).isEqualTo(1L);

      adapter.setDefaultOutcome(HoldOutcome.pending("EXTERNAL_TIMEOUT"));
      String reconcilableBody = JSON.writeValueAsString(Map.of("businessId", EXTERNAL_BUSINESS_ID,
          "items", List.of(Map.of("productId", productId, "quantity", 1))));
      HttpResponse<String> reconcilable = post(
          baseUrl + "/api/v1/orders", customerToken, UUID.randomUUID().toString(), reconcilableBody);
      assertThat(reconcilable.statusCode()).isEqualTo(202);
      UUID reconciliationId = UUID.fromString(
          JSON.readTree(reconcilable.body()).path("order").path("orderId").asText());
      adapter.setState(reconciliationId, HoldOutcome.confirmed());
      adapter.overlappingQueries = new CountDownLatch(2);
      var pool = Executors.newFixedThreadPool(2);
      try {
        Callable<HttpResponse<String>> read =
            () -> getAuth(baseUrl + "/api/v1/orders/" + reconciliationId, customerToken);
        for (var result : pool.invokeAll(List.of(read, read))) {
          var response = result.get();
          assertThat(response.statusCode()).isEqualTo(200);
          assertThat(JSON.readTree(response.body()).path("order").path("status").asText()).isEqualTo("CONFIRMED");
        }
      } finally {
        adapter.overlappingQueries = null;
        pool.shutdownNow();
      }
      assertThat(count(jdbc, "outbox_event")).isEqualTo(2);

      adapter.setDefaultOutcome(HoldOutcome.failed("INSUFFICIENT_EXTERNAL_STOCK"));
      String externalBody = "{\"businessId\":\"" + EXTERNAL_BUSINESS_ID + "\",\"items\":[{\"productId\":\"" + productId
          + "\",\"quantity\":1}]}";
      HttpResponse<String> rejected = post(
          baseUrl + "/api/v1/orders", customerToken, UUID.randomUUID().toString(), externalBody);
      assertThat(rejected.statusCode()).isEqualTo(200);
      assertThat(JSON.readTree(rejected.body()).path("order").path("status").asText()).isEqualTo("HOLD_FAILED");
      adapter.acquireUnavailable = true;
      HttpResponse<String> unavailable = post(
          baseUrl + "/api/v1/orders", customerToken, UUID.randomUUID().toString(), externalBody);
      assertThat(unavailable.statusCode()).isEqualTo(202);
      assertThat(JSON.readTree(unavailable.body()).path("order").path("pendingReason").asText())
          .isEqualTo("EXTERNAL_UNAVAILABLE");
      assertThat(count(jdbc, "outbox_event")).isEqualTo(2);
      String localCustomer = createSession(baseUrl, "CUSTOMER", null);
      HttpResponse<String> localRes = post(baseUrl + "/api/v1/orders", localCustomer,
          "local-" + UUID.randomUUID(), "{\"items\":[{\"productId\":\"" + productId + "\",\"quantity\":1}]}");
      assertThat(localRes.statusCode()).isEqualTo(201);
      assertThat(adapter.acquireCalls.get()).isEqualTo(6);
      assertThat(jdbc.queryForObject("SELECT stock_quantity FROM products WHERE id = ?", Integer.class, productId))
          .isEqualTo(stockBefore - 1);
      assertThat(count(jdbc, "outbox_event")).isEqualTo(3L);
    }
  }

  private static long count(JdbcTemplate jdbc, String table) {
    Long total = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    return total == null ? 0L : total;
  }

  private static String createSession(String baseUrl, String role, UUID businessId) throws Exception {
    String body = businessId == null
        ? "{\"role\":\"" + role + "\"}"
        : "{\"role\":\"" + role + "\",\"businessId\":\"" + businessId + "\"}";
    HttpResponse<String> res = post(baseUrl + "/api/v1/sessions", null, null, body);
    assertThat(res.statusCode()).isEqualTo(201);
    return JSON.readTree(res.body()).path("session").path("token").asText();
  }

  private static HttpResponse<String> get(String url) throws Exception {
    return HTTP.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> getAuth(String url, String token) throws Exception {
    return HTTP.send(HttpRequest.newBuilder(URI.create(url)).header("Authorization", "Bearer " + token)
        .GET().build(), HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> put(String url, String token, String body) throws Exception {
    return HTTP.send(HttpRequest.newBuilder(URI.create(url))
        .header("Authorization", "Bearer " + token)
        .header("Content-Type", "application/json")
        .PUT(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> post(
      String url, String token, String idempotencyKey, String body) throws Exception {
    HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body));
    if (token != null) {
      builder.header("Authorization", "Bearer " + token);
    }
    if (idempotencyKey != null) {
      builder.header("Idempotency-Key", idempotencyKey);
    }
    return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }
}
