package com.commercehub.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.commercehub.CommerceHubApplication;
import com.commercehub.quotes.QuoteService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Set;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;

class OrderConcurrencyAndRecoveryTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final HttpClient HTTP = HttpClient.newHttpClient();

  @Test
  void competesForLastUnitOnH2() throws Exception {
    try (ConfigurableApplicationContext context = start("jdbc:h2:mem:ch03_last_unit;MODE=PostgreSQL")) {
      assertLastUnitRace(context);
    }
  }

  @Test
  void competesForLastUnitOnIsolatedPostgres() throws Exception {
    try (EmbeddedPostgres postgres = EmbeddedPostgres.builder().start();
        ConfigurableApplicationContext context = start(
            postgres.getJdbcUrl("postgres", "postgres"),
            "--spring.datasource.username=postgres", "--spring.datasource.driver-class-name=org.postgresql.Driver")) {
      assertLastUnitRace(context);
    }
  }

  private void assertLastUnitRace(ConfigurableApplicationContext context) throws Exception {
    int port = context.getEnvironment().getProperty("local.server.port", Integer.class, 0);
    String baseUrl = "http://127.0.0.1:" + port;
    JdbcTemplate jdbc = new JdbcTemplate(context.getBean(DataSource.class));

    JsonNode lamp = JSON.readTree(get(baseUrl + "/api/v1/products/reading-lamp").body());
    UUID lampId = UUID.fromString(lamp.path("id").asText());
    jdbc.update("UPDATE products SET stock_quantity = 1 WHERE id = ?", lampId);

    String customerA = createSession(baseUrl, "CUSTOMER");
    String customerB = createSession(baseUrl, "CUSTOMER");

    String quoteJsonA = post(baseUrl + "/api/v2/quotes", customerA, null,
        "{\"items\":[{\"productId\":\"" + lampId + "\",\"quantity\":1}]}").body();
    String quoteIdA = JSON.readTree(quoteJsonA).path("quote").path("quoteId").asText();

    String quoteJsonB = post(baseUrl + "/api/v2/quotes", customerB, null,
        "{\"items\":[{\"productId\":\"" + lampId + "\",\"quantity\":1}]}").body();
    String quoteIdB = JSON.readTree(quoteJsonB).path("quote").path("quoteId").asText();

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      RaceGate gate = context.getBean(RaceGate.class);
      gate.arm(context.getBean(DataSource.class));
      String bodyA = "{\"quoteId\":\"" + quoteIdA + "\",\"items\":[{\"productId\":\"" + lampId
          + "\",\"quantity\":1}]}";
      String bodyB = "{\"quoteId\":\"" + quoteIdB + "\",\"items\":[{\"productId\":\"" + lampId
          + "\",\"quantity\":1}]}";

      Callable<HttpResponse<String>> callA = () -> {
        return post(baseUrl + "/api/v1/orders", customerA, UUID.randomUUID().toString(), bodyA);
      };
      Callable<HttpResponse<String>> callB = () -> {
        return post(baseUrl + "/api/v1/orders", customerB, UUID.randomUUID().toString(), bodyB);
      };
      List<Future<HttpResponse<String>>> results = pool.invokeAll(List.of(callA, callB));
      HttpResponse<String> r1 = results.get(0).get();
      HttpResponse<String> r2 = results.get(1).get();

      assertThat(gate.connections).hasSize(2);
      assertThat(List.of(r1.statusCode(), r2.statusCode())).containsExactlyInAnyOrder(201, 409);
      HttpResponse<String> won = r1.statusCode() == 201 ? r1 : r2;
      String wonToken = r1.statusCode() == 201 ? customerA : customerB;
      String wonQuoteId = r1.statusCode() == 201 ? quoteIdA : quoteIdB;
      String wonBody = r1.statusCode() == 201 ? bodyA : bodyB;
      String wonKey = JSON.readTree(won.body()).path("order").path("orderId").asText();

      Integer remainingStock = jdbc.queryForObject(
          "SELECT stock_quantity FROM products WHERE id = ?", Integer.class, lampId);
      assertThat(remainingStock).isZero();
      assertThat(count(jdbc, "customer_orders")).isEqualTo(1L);
      assertThat(count(jdbc, "outbox_event")).isEqualTo(1L);

      HttpResponse<String> sameQuoteNewKey = post(
          baseUrl + "/api/v1/orders", wonToken, UUID.randomUUID().toString(), wonBody);
      assertThat(sameQuoteNewKey.statusCode()).isEqualTo(200);
      JsonNode sameQuoteJson = JSON.readTree(sameQuoteNewKey.body());
      assertThat(sameQuoteJson.path("duplicate").asBoolean()).isTrue();
      assertThat(sameQuoteJson.path("order").path("orderId").asText()).isEqualTo(wonKey);
      assertThat(sameQuoteJson.path("order").path("quoteId").asText()).isEqualTo(wonQuoteId);
      assertThat(count(jdbc, "customer_orders")).isEqualTo(1L);
      assertThat(count(jdbc, "outbox_event")).isEqualTo(1L);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void concurrentKeysForTheSameQuoteReturnTheSameOrder() throws Exception {
    try (ConfigurableApplicationContext context = start("jdbc:h2:mem:ch03_same_quote;MODE=PostgreSQL")) {
      int port = context.getEnvironment().getProperty("local.server.port", Integer.class, 0);
      String url = "http://127.0.0.1:" + port;
      String token = createSession(url, "CUSTOMER");
      String productId = JSON.readTree(get(url + "/api/v1/products/reading-lamp").body()).path("id").asText();
      var items = List.of(java.util.Map.of("productId", productId, "quantity", 1));
      String quoteId = JSON.readTree(post(
          url + "/api/v2/quotes", token, null, JSON.writeValueAsString(java.util.Map.of("items", items))).body())
          .path("quote").path("quoteId").asText();
      String body = JSON.writeValueAsString(java.util.Map.of("quoteId", quoteId, "items", items));
      RaceGate gate = context.getBean(RaceGate.class);
      gate.arm(context.getBean(DataSource.class));

      ExecutorService pool = Executors.newFixedThreadPool(2);
      try {
        Callable<HttpResponse<String>> submit = () -> post(
            url + "/api/v1/orders", token, UUID.randomUUID().toString(), body);
        var results = pool.invokeAll(List.of(submit, submit));
        var first = results.get(0).get();
        var second = results.get(1).get();
        assertThat(gate.connections).hasSize(2);
        assertThat(List.of(first.statusCode(), second.statusCode())).containsExactlyInAnyOrder(201, 200);
        assertThat(JSON.readTree(first.body()).path("order").path("orderId"))
            .isEqualTo(JSON.readTree(second.body()).path("order").path("orderId"));

        String changedBody = JSON.writeValueAsString(java.util.Map.of("quoteId", quoteId, "promoCode", "HELLO10",
            "items", items));
        var changed = post(url + "/api/v1/orders", token, UUID.randomUUID().toString(), changedBody);
        assertThat(changed.statusCode()).isEqualTo(409);
        assertThat(JSON.readTree(changed.body()).path("code").asText()).isEqualTo("QUOTE_MISMATCH");
      } finally {
        pool.shutdownNow();
      }
    }
  }

  @Test
  void lostResponseRetrySameKeyConfirmsOnceDifferentBodyReturns409AndProcessRestartRecoversSameOrder()
      throws Exception {
    String dbUrl = "jdbc:h2:mem:ch03_restart_test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    String accessKey = "guest_access_key_that_is_43_chars_long_9999";
    String idempotencyKey = "checkout-" + UUID.randomUUID();
    String firstOrderId;
    UUID coffeeId;
    String quoteId;

    try (ConfigurableApplicationContext ctx1 = start(dbUrl)) {
      int port1 = ctx1.getEnvironment().getProperty("local.server.port", Integer.class, 0);
      String base1 = "http://127.0.0.1:" + port1;
      coffeeId = UUID.fromString(JSON.readTree(get(base1 + "/api/v1/products/daybreak-coffee").body())
          .path("id").asText());
      quoteId = JSON.readTree(post(base1 + "/api/v2/quotes", null, null,
          "{\"items\":[{\"productId\":\"" + coffeeId + "\",\"quantity\":2}]}").body())
          .path("quote").path("quoteId").asText();
      String orderBody = "{\"quoteId\":\"" + quoteId + "\",\"items\":[{\"productId\":\"" + coffeeId
          + "\",\"quantity\":2}]}";

      HttpResponse<String> created = postGuest(base1 + "/api/v1/orders", idempotencyKey, accessKey, orderBody);
      assertThat(created.statusCode()).isEqualTo(201);
      firstOrderId = JSON.readTree(created.body()).path("order").path("orderId").asText();

      HttpResponse<String> replay = postGuest(base1 + "/api/v1/orders", idempotencyKey, accessKey, orderBody);
      assertThat(replay.statusCode()).isEqualTo(200);
      assertThat(JSON.readTree(replay.body()).path("order").path("orderId").asText()).isEqualTo(firstOrderId);

      String changedBody = "{\"items\":[{\"productId\":\"" + coffeeId + "\",\"quantity\":1}]}";
      HttpResponse<String> conflict = postGuest(base1 + "/api/v1/orders", idempotencyKey, accessKey, changedBody);
      assertThat(conflict.statusCode()).isEqualTo(409);
      assertThat(JSON.readTree(conflict.body()).path("code").asText()).isEqualTo("IDEMPOTENCY_CONFLICT");
    }

    try (ConfigurableApplicationContext ctx2 = start(dbUrl)) {
      int port2 = ctx2.getEnvironment().getProperty("local.server.port", Integer.class, 0);
      String base2 = "http://127.0.0.1:" + port2;
      String sameBody = "{\"quoteId\":\"" + quoteId + "\",\"items\":[{\"productId\":\"" + coffeeId
          + "\",\"quantity\":2}]}";
      HttpResponse<String> afterRestart = postGuest(base2 + "/api/v1/orders", idempotencyKey, accessKey, sameBody);
      assertThat(afterRestart.statusCode()).isEqualTo(200);
      assertThat(JSON.readTree(afterRestart.body()).path("order").path("orderId").asText()).isEqualTo(firstOrderId);
      HttpResponse<String> getOrder = getWithAccessKey(
          base2 + "/api/v1/orders/" + firstOrderId, accessKey);
      assertThat(getOrder.statusCode()).isEqualTo(200);
      assertThat(JSON.readTree(getOrder.body()).path("order").path("orderId").asText()).isEqualTo(firstOrderId);
    }
  }

  private static ConfigurableApplicationContext start(String dbUrl, String... extra) {
    var arguments = new ArrayList<>(List.of(extra));
    arguments.addAll(List.of("--server.port=0", "--spring.datasource.url=" + dbUrl,
        "--commercehub.events.enabled=true", "--commercehub.events.workers-enabled=false"));
    return new SpringApplicationBuilder(CommerceHubApplication.class, RaceConfiguration.class)
        .profiles("test")
        .run(arguments.toArray(String[]::new));
  }

  @TestConfiguration
  static class RaceConfiguration {
    @Bean
    static RaceGate raceGate() {
      return new RaceGate();
    }
  }

  static class RaceGate implements BeanPostProcessor {
    private final Set<Connection> connections = ConcurrentHashMap.newKeySet();
    private final CountDownLatch bothTransactionsStarted = new CountDownLatch(2);
    private volatile DataSource source;

    void arm(DataSource source) {
      this.source = source;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String name) {
      if (bean instanceof QuoteService quotes) {
        QuoteService monitored = spy(quotes);
        doAnswer(invocation -> {
          if (source != null && bothTransactionsStarted.getCount() > 0) {
            awaitOtherTransaction();
          }
          return invocation.callRealMethod();
        }).when(monitored).findQuoteForUpdate(any());
        return monitored;
      }
      return bean;
    }

    private void awaitOtherTransaction() throws InterruptedException {
      Connection connection = DataSourceUtils.getConnection(source);
      try {
        connections.add(connection);
        bothTransactionsStarted.countDown();
        assertThat(bothTransactionsStarted.await(10, TimeUnit.SECONDS)).isTrue();
      } finally {
        DataSourceUtils.releaseConnection(connection, source);
      }
    }
  }

  private static long count(JdbcTemplate jdbc, String table) {
    Long total = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    return total == null ? 0L : total;
  }

  private static String createSession(String baseUrl, String role) throws Exception {
    HttpResponse<String> res = post(baseUrl + "/api/v1/sessions", null, null, "{\"role\":\"" + role + "\"}");
    assertThat(res.statusCode()).isEqualTo(201);
    return JSON.readTree(res.body()).path("session").path("token").asText();
  }

  private static HttpResponse<String> get(String url) throws Exception {
    return HTTP.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> getWithAccessKey(String url, String key) throws Exception {
    return HTTP.send(HttpRequest.newBuilder(URI.create(url)).header("X-Order-Access-Key", key).GET().build(),
        HttpResponse.BodyHandlers.ofString());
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

  private static HttpResponse<String> postGuest(
      String url, String idempotencyKey, String accessKey, String body) throws Exception {
    HttpRequest request = HttpRequest.newBuilder(URI.create(url))
        .header("Content-Type", "application/json")
        .header("Idempotency-Key", idempotencyKey)
        .header("X-Order-Access-Key", accessKey)
        .POST(HttpRequest.BodyPublishers.ofString(body))
        .build();
    return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
  }
}
