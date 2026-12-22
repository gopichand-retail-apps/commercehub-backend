package com.commercehub.quotes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:ch02_quotes;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
    "commercehub.events.enabled=true",
    "commercehub.events.workers-enabled=false",
    "commercehub.rate-limit.max-requests=1000",
    "commercehub.tax-basis-points=825"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PersistedQuoteApiTest {
  private static final UUID DEFAULT_BUSINESS_ID = UUID.fromString("11111111-1111-4111-8111-111111111101");
  private static final AtomicReference<Instant> NOW = new AtomicReference<>(
      Instant.parse("2026-12-06T10:00:00Z"));

  @TestConfiguration
  static class MutableClockConfig {
    @Bean
    @Primary
    Clock testClock() {
      return new Clock() {
        @Override
        public ZoneOffset getZone() {
          return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
          return this;
        }

        @Override
        public Instant instant() {
          return NOW.get();
        }
      };
    }
  }

  @Autowired
  private MockMvc mockMvc;

  @Autowired
  private ObjectMapper objectMapper;

  @Autowired
  private JdbcTemplate jdbc;

  @Test
  void persistsQuotesRevalidatesPriceChangesAndProtectsOwnershipAndCurrency() throws Exception {
    NOW.set(Instant.parse("2026-12-06T10:00:00Z"));
    String merchantToken = createSession("MERCHANT");
    String customerA = createSession("CUSTOMER");
    String customerB = createSession("CUSTOMER");

    JsonNode mug = product("dawn-stoneware-mug");
    JsonNode coffee = product("daybreak-coffee");
    UUID mugId = UUID.fromString(mug.path("id").asText());
    UUID coffeeId = UUID.fromString(coffee.path("id").asText());
    int mugStockBefore = mug.path("stockQuantity").asInt();

    MvcResult quoteResult1 = mockMvc.perform(post("/api/v1/orders/quote")
            .header("Authorization", "Bearer " + customerA)
            .contentType(MediaType.APPLICATION_JSON)
            .content(quoteBody(mugId, 2, "HELLO10", null)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.quote.quoteId").isString())
        .andExpect(jsonPath("$.quote.expiresAt").isString())
        .andExpect(jsonPath("$.quote.subtotalMinor").value(5_600))
        .andExpect(jsonPath("$.quote.discountMinor").value(560))
        .andExpect(jsonPath("$.quote.taxMinor").value(416))
        .andExpect(jsonPath("$.quote.shippingMinor").value(495))
        .andExpect(jsonPath("$.quote.totalMinor").value(5_951))
        .andExpect(jsonPath("$.quote.lines[0].priceVersionId").isString())
        .andReturn();
    JsonNode q1 = objectMapper.readTree(quoteResult1.getResponse().getContentAsString()).path("quote");
    String quoteId1 = q1.path("quoteId").asText();

    MvcResult quoteResult2 = mockMvc.perform(post("/api/v2/quotes")
            .header("Authorization", "Bearer " + customerA)
            .contentType(MediaType.APPLICATION_JSON)
            .content(quoteBody(mugId, 2, "HELLO10", null)))
        .andExpect(status().isOk())
        .andReturn();
    assertThat(objectMapper.readTree(quoteResult2.getResponse().getContentAsString())
        .path("quote").path("quoteId").asText()).isEqualTo(quoteId1);

    mockMvc.perform(post("/api/v1/orders")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .header("Authorization", "Bearer " + customerB)
            .contentType(MediaType.APPLICATION_JSON)
            .content(quoteBody(mugId, 2, "HELLO10", quoteId1)))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("QUOTE_NOT_FOUND"));

    mockMvc.perform(post("/api/v1/orders")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .header("Authorization", "Bearer " + customerA)
            .contentType(MediaType.APPLICATION_JSON)
            .content(quoteBody(mugId, 1, "HELLO10", quoteId1)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("QUOTE_MISMATCH"));

    JsonNode offerJson = objectMapper.readTree(
        mockMvc.perform(get("/api/v2/offers/{id}", mugId).header("Authorization", "Bearer " + merchantToken))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString());
    String openPvId = offerJson.path("priceVersions").get(0).path("id").asText();
    String changeAt = "2026-12-06T10:02:00Z";
    mockMvc.perform(post("/api/v2/offers/{id}/price-versions/{pvId}/close", mugId, openPvId)
            .header("Authorization", "Bearer " + merchantToken)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"effectiveTo\":\"" + changeAt + "\"}"))
        .andExpect(status().isOk());
    mockMvc.perform(post("/api/v2/offers/{id}/publish", mugId)
            .header("Authorization", "Bearer " + merchantToken)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"currency\":\"USD\",\"unitPriceMinor\":3100,"
                + "\"effectiveFrom\":\"" + changeAt + "\",\"effectiveTo\":null}"))
        .andExpect(status().isOk());

    NOW.set(Instant.parse("2026-12-06T10:03:00Z"));
    long ordersBefore = count("customer_orders");
    long outboxBefore = count("outbox_event");
    MvcResult changedResult = mockMvc.perform(post("/api/v1/orders")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .header("Authorization", "Bearer " + customerA)
            .contentType(MediaType.APPLICATION_JSON)
            .content(quoteBody(mugId, 2, "HELLO10", quoteId1)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("QUOTE_CHANGED"))
        .andExpect(jsonPath("$.details.changedLines[0].productId").value(mugId.toString()))
        .andExpect(jsonPath("$.details.refreshedQuote.quoteId").isString())
        .andExpect(jsonPath("$.details.refreshedQuote.lines[0].unitPriceMinor").value(3_100))
        .andReturn();
    assertThat(count("customer_orders")).isEqualTo(ordersBefore);
    assertThat(count("outbox_event")).isEqualTo(outboxBefore);
    assertThat(product("dawn-stoneware-mug").path("stockQuantity").asInt()).isEqualTo(mugStockBefore);

    String refreshedQuoteId = objectMapper.readTree(changedResult.getResponse().getContentAsString())
        .path("details").path("refreshedQuote").path("quoteId").asText();
    assertThat(refreshedQuoteId).isNotEqualTo(quoteId1);

    NOW.set(Instant.parse("2026-12-06T10:30:00Z"));
    mockMvc.perform(post("/api/v1/orders")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .header("Authorization", "Bearer " + customerA)
            .contentType(MediaType.APPLICATION_JSON)
            .content(quoteBody(mugId, 2, "HELLO10", refreshedQuoteId)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("QUOTE_EXPIRED"));

    JsonNode coffeeOffer = objectMapper.readTree(
        mockMvc.perform(get("/api/v2/offers/{id}", coffeeId).header("Authorization", "Bearer " + merchantToken))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString());
    String coffeePvId = coffeeOffer.path("priceVersions").get(0).path("id").asText();
    mockMvc.perform(post("/api/v2/offers/{id}/price-versions/{pvId}/close", coffeeId, coffeePvId)
            .header("Authorization", "Bearer " + merchantToken)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"effectiveTo\":\"2026-12-06T10:25:00Z\"}"))
        .andExpect(status().isOk());
    mockMvc.perform(post("/api/v2/offers/{id}/publish", coffeeId)
            .header("Authorization", "Bearer " + merchantToken)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"currency\":\"CAD\",\"unitPriceMinor\":2500,"
                + "\"effectiveFrom\":\"2026-12-06T10:25:00Z\",\"effectiveTo\":null}"))
        .andExpect(status().isOk());

    String mixedBody = "{\"businessId\":\"" + DEFAULT_BUSINESS_ID + "\",\"items\":["
        + "{\"productId\":\"" + mugId + "\",\"quantity\":1},"
        + "{\"productId\":\"" + coffeeId + "\",\"quantity\":1}]}";
    mockMvc.perform(post("/api/v2/quotes")
            .header("Authorization", "Bearer " + customerA)
            .contentType(MediaType.APPLICATION_JSON)
            .content(mixedBody))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.code").value("MIXED_CURRENCY"));

    mockMvc.perform(post("/api/v2/quotes")
            .header("Authorization", "Bearer " + customerA)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"businessId\":\"" + UUID.randomUUID() + "\","
                + "\"items\":[{\"productId\":\"" + mugId + "\",\"quantity\":1}]}"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("BUSINESS_NOT_FOUND"));

    mockMvc.perform(post("/api/v2/quotes")
            .header("Authorization", "Bearer " + customerA)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"businessId\":\"" + DEFAULT_BUSINESS_ID + "\","
                + "\"items\":[{\"productId\":\"" + coffeeId + "\",\"quantity\":1}]}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.quote.currency").value("CAD"))
        .andExpect(jsonPath("$.quote.lines[0].unitPriceMinor").value(2_500));

    JsonNode freshMugQuote = objectMapper.readTree(
        mockMvc.perform(post("/api/v2/quotes")
                .header("Authorization", "Bearer " + customerA)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"businessId\":\"" + DEFAULT_BUSINESS_ID + "\",\"promoCode\":\"HELLO10\","
                    + "\"items\":[{\"productId\":\"" + mugId + "\",\"quantity\":2}]}"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString()).path("quote");
    String freshMugQuoteId = freshMugQuote.path("quoteId").asText();

    mockMvc.perform(post("/api/v1/orders")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .header("Authorization", "Bearer " + customerA)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"businessId\":\"" + UUID.randomUUID() + "\",\"quoteId\":\"" + freshMugQuoteId
                + "\",\"promoCode\":\"HELLO10\","
                + "\"items\":[{\"productId\":\"" + mugId + "\",\"quantity\":2}]}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("QUOTE_MISMATCH"));

    mockMvc.perform(post("/api/v1/orders")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .header("Authorization", "Bearer " + customerA)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"businessId\":\"" + DEFAULT_BUSINESS_ID + "\",\"quoteId\":\"" + freshMugQuoteId
                + "\",\"promoCode\":\"OTHER10\","
                + "\"items\":[{\"productId\":\"" + mugId + "\",\"quantity\":2}]}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("QUOTE_MISMATCH"));

    mockMvc.perform(post("/api/v1/orders")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .header("Authorization", "Bearer " + customerA)
            .contentType(MediaType.APPLICATION_JSON)
            .content(quoteBody(mugId, 2, "HELLO10", UUID.randomUUID().toString())))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("QUOTE_NOT_FOUND"));

    MvcResult firstOrder = mockMvc.perform(post("/api/v1/orders")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .header("Authorization", "Bearer " + customerA)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"businessId\":\"" + DEFAULT_BUSINESS_ID + "\",\"quoteId\":\"" + freshMugQuoteId
                + "\",\"promoCode\":\"HELLO10\","
                + "\"items\":[{\"productId\":\"" + mugId + "\",\"quantity\":2}]}"))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.order.status").value("CONFIRMED"))
        .andExpect(jsonPath("$.order.quoteId").value(freshMugQuoteId))
        .andExpect(jsonPath("$.order.totalMinor").value(freshMugQuote.path("totalMinor").asLong()))
        .andReturn();
    String firstOrderId = objectMapper.readTree(firstOrder.getResponse().getContentAsString())
        .path("order").path("orderId").asText();

    String consumedState = jdbc.queryForObject(
        "SELECT state FROM quote WHERE id = ?", String.class, UUID.fromString(freshMugQuoteId));
    assertThat(consumedState).isEqualTo("CONSUMED");

    mockMvc.perform(post("/api/v1/orders")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .header("Authorization", "Bearer " + customerA)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"businessId\":\"" + DEFAULT_BUSINESS_ID + "\",\"quoteId\":\"" + freshMugQuoteId
                + "\",\"promoCode\":\"HELLO10\","
                + "\"items\":[{\"productId\":\"" + mugId + "\",\"quantity\":2}]}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.duplicate").value(true))
        .andExpect(jsonPath("$.order.orderId").value(firstOrderId));

    JsonNode orphanConsumedQuote = objectMapper.readTree(
        mockMvc.perform(post("/api/v2/quotes")
                .header("Authorization", "Bearer " + customerA)
                .contentType(MediaType.APPLICATION_JSON)
                .content(quoteBody(mugId, 1, null, null)))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString()).path("quote");
    String orphanQuoteId = orphanConsumedQuote.path("quoteId").asText();
    jdbc.update("UPDATE quote SET state = 'CONSUMED' WHERE id = ?", UUID.fromString(orphanQuoteId));
    mockMvc.perform(post("/api/v1/orders")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .header("Authorization", "Bearer " + customerA)
            .contentType(MediaType.APPLICATION_JSON)
            .content(quoteBody(mugId, 1, null, orphanQuoteId)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("QUOTE_ALREADY_USED"));

    String guestAccessKey = "guest_access_key_that_is_43_chars_long_1234";
    JsonNode anonQuote = objectMapper.readTree(
        mockMvc.perform(post("/api/v2/quotes")
                .contentType(MediaType.APPLICATION_JSON)
                .content(quoteBody(mugId, 1, null, null)))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString()).path("quote");
    String anonQuoteId = anonQuote.path("quoteId").asText();

    mockMvc.perform(post("/api/v1/orders")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .header("X-Order-Access-Key", guestAccessKey)
            .contentType(MediaType.APPLICATION_JSON)
            .content(quoteBody(mugId, 1, null, anonQuoteId)))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.order.status").value("CONFIRMED"));

    JsonNode rotatedOffer = objectMapper.readTree(
        mockMvc.perform(get("/api/v2/offers/{id}", mugId).header("Authorization", "Bearer " + merchantToken))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString());
    String activePvId = rotatedOffer.path("priceVersions").get(1).path("id").asText();
    String rotateAt = "2026-12-06T10:31:00Z";
    mockMvc.perform(post("/api/v2/offers/{id}/price-versions/{pvId}/close", mugId, activePvId)
            .header("Authorization", "Bearer " + merchantToken)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"effectiveTo\":\"" + rotateAt + "\"}"))
        .andExpect(status().isOk());
    mockMvc.perform(post("/api/v2/offers/{id}/publish", mugId)
            .header("Authorization", "Bearer " + merchantToken)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"currency\":\"USD\",\"unitPriceMinor\":3100,"
                + "\"effectiveFrom\":\"" + rotateAt + "\",\"effectiveTo\":null}"))
        .andExpect(status().isOk());

    UUID bottleId = UUID.fromString(product("trail-steel-bottle").path("id").asText());
    JsonNode beforeRotateQuote = objectMapper.readTree(
        mockMvc.perform(post("/api/v2/quotes")
                .header("Authorization", "Bearer " + customerA)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"items\":[{\"productId\":\"" + mugId + "\",\"quantity\":1},"
                    + "{\"productId\":\"" + bottleId + "\",\"quantity\":1}]}"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString()).path("quote");

    NOW.set(Instant.parse("2026-12-06T10:32:00Z"));
    mockMvc.perform(post("/api/v1/orders")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .header("Authorization", "Bearer " + customerA)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"quoteId\":\"" + beforeRotateQuote.path("quoteId").asText()
                + "\",\"items\":[{\"productId\":\"" + mugId + "\",\"quantity\":1},"
                + "{\"productId\":\"" + bottleId + "\",\"quantity\":1}]}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("QUOTE_CHANGED"))
        .andExpect(jsonPath("$.details.changedLines.length()").value(1));
  }

  private long count(String table) {
    Long total = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    return total == null ? 0L : total;
  }

  private String createSession(String role) throws Exception {
    MvcResult result = mockMvc.perform(post("/api/v1/sessions")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"role\":\"" + role + "\"}"))
        .andExpect(status().isCreated())
        .andReturn();
    return objectMapper.readTree(result.getResponse().getContentAsString()).path("session").path("token").asText();
  }

  private JsonNode product(String slug) throws Exception {
    MvcResult result = mockMvc.perform(get("/api/v1/products/{slug}", slug))
        .andExpect(status().isOk())
        .andReturn();
    return objectMapper.readTree(result.getResponse().getContentAsString());
  }

  private static String quoteBody(UUID productId, int quantity, String promoCode, String quoteId) {
    String promoPart = promoCode == null ? "" : ",\"promoCode\":\"" + promoCode + "\"";
    String quotePart = quoteId == null ? "" : ",\"quoteId\":\"" + quoteId + "\"";
    return "{\"items\":[{\"productId\":\"" + productId + "\",\"quantity\":" + quantity + "}]"
        + promoPart + quotePart + "}";
  }
}
