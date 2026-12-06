package com.commercehub.offers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commercehub.api.CommerceException;
import com.commercehub.offers.OfferDtos.PublishOfferRequest;
import com.commercehub.security.SyntheticPrincipal;
import com.commercehub.security.SyntheticRole;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:ch01_coverage;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
    "commercehub.rate-limit.max-requests=1000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OfferServiceAndControllerTest {
  private static final UUID DEFAULT_BUSINESS_ID = UUID.fromString("11111111-1111-4111-8111-111111111101");
  private static final UUID SECOND_BUSINESS_ID = UUID.fromString("11111111-1111-4111-8111-111111111102");

  @Autowired
  private MockMvc mockMvc;

  @Autowired
  private ObjectMapper objectMapper;

  @Autowired
  private JdbcTemplate jdbc;

  @Autowired
  private OfferService offerService;

  @Test
  void coversBusinessesMerchantListingsClosePriceVersionsAndValidationBranches() throws Exception {
    mockMvc.perform(get("/api/v2/businesses"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.businesses.length()").value(2));

    mockMvc.perform(get("/api/v2/offers"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.offers.length()").value(8));

    mockMvc.perform(get("/api/v2/offers").queryParam("businessId", UUID.randomUUID().toString()))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("BUSINESS_NOT_FOUND"));

    mockMvc.perform(post("/api/v1/sessions")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"role\":\"MERCHANT\",\"businessId\":\"" + UUID.randomUUID() + "\"}"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("BUSINESS_NOT_FOUND"));

    String merchantDefault = createSession("MERCHANT", null);
    String merchantTwo = createSession("MERCHANT", SECOND_BUSINESS_ID);
    String supportToken = createSession("SUPPORT", null);

    mockMvc.perform(get("/api/v2/merchant/offers"))
        .andExpect(status().isUnauthorized());
    mockMvc.perform(get("/api/v2/merchant/offers").header("Authorization", "Bearer " + supportToken))
        .andExpect(status().isForbidden());
    mockMvc.perform(get("/api/v2/merchant/offers")
            .header("Authorization", "Bearer " + merchantDefault)
            .queryParam("businessId", SECOND_BUSINESS_ID.toString()))
        .andExpect(status().isNotFound());
    mockMvc.perform(get("/api/v2/merchant/offers")
            .header("Authorization", "Bearer " + merchantDefault)
            .queryParam("businessId", DEFAULT_BUSINESS_ID.toString()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.offers.length()").value(8));
    mockMvc.perform(get("/api/v2/merchant/offers").header("Authorization", "Bearer " + merchantDefault))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.offers.length()").value(8));

    UUID offerId = UUID.randomUUID();
    mockMvc.perform(put("/api/v2/offers/{id}", offerId)
            .header("Authorization", "Bearer " + merchantTwo)
            .header("If-Match", "\"1\"")
            .contentType(MediaType.APPLICATION_JSON)
            .content(payload("sku-invalid-create", "Title", null, "USD", 500,
                "2026-01-01T00:00:00Z", null)))
        .andExpect(status().isPreconditionFailed());

    mockMvc.perform(put("/api/v2/offers/{id}", offerId)
            .header("Authorization", "Bearer " + merchantTwo)
            .contentType(MediaType.APPLICATION_JSON)
            .content(payload("  ", "Title", null, "USD", 500, "2026-01-01T00:00:00Z", null)))
        .andExpect(status().isBadRequest());

    mockMvc.perform(put("/api/v2/offers/{id}", offerId)
            .header("Authorization", "Bearer " + merchantTwo)
            .contentType(MediaType.APPLICATION_JSON)
            .content(payload("sku-bad-range", "Title", null, "USD", 500,
                "2026-06-01T00:00:00Z", "2026-06-01T00:00:00Z")))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("INVALID_PRICE_INTERVAL"));

    mockMvc.perform(put("/api/v2/offers/{id}", offerId)
            .header("Authorization", "Bearer " + merchantTwo)
            .contentType(MediaType.APPLICATION_JSON)
            .content(payload("sku-missing-prod", "Title", UUID.randomUUID(), "USD", 500,
                "2026-01-01T00:00:00Z", null)))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("PRODUCT_NOT_FOUND"));

    MvcResult created = mockMvc.perform(put("/api/v2/offers/{id}", offerId)
            .header("Authorization", "Bearer " + merchantTwo)
            .header("If-Match", "*")
            .contentType(MediaType.APPLICATION_JSON)
            .content(payload("sku-open", "Open Item", null, "USD", 1200,
                "2026-01-01T00:00:00Z", null)))
        .andExpect(status().isCreated())
        .andReturn();
    String pvId = objectMapper.readTree(created.getResponse().getContentAsString())
        .path("priceVersions").get(0).path("id").asText();

    mockMvc.perform(put("/api/v2/offers/{id}", offerId)
            .header("Authorization", "Bearer " + merchantTwo)
            .contentType(MediaType.APPLICATION_JSON)
            .content(payload("sku-open", "Open Item", null, "EUR", 1100,
                "2026-01-01T00:00:00Z", null)))
        .andExpect(status().is(428))
        .andExpect(jsonPath("$.code").value("PRECONDITION_REQUIRED"));

    mockMvc.perform(put("/api/v2/offers/{id}", offerId)
            .header("Authorization", "Bearer " + merchantTwo)
            .header("If-Match", "0")
            .contentType(MediaType.APPLICATION_JSON)
            .content(payload("sku-open", "Open Item", null, "EUR", 1100,
                "2026-01-01T00:00:00Z", null)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("INVALID_IF_MATCH"));

    mockMvc.perform(put("/api/v2/offers/{id}", offerId)
            .header("Authorization", "Bearer " + merchantTwo)
            .header("If-Match", "W/\"1\"")
            .contentType(MediaType.APPLICATION_JSON)
            .content(payload("sku-open", "Open Item", null, "EUR", 1100,
                "2026-01-01T00:00:00Z", null)))
        .andExpect(status().isOk())
        .andExpect(header().string("ETag", "\"2\""));

    mockMvc.perform(put("/api/v2/offers/{id}", UUID.randomUUID())
            .header("Authorization", "Bearer " + merchantTwo)
            .contentType(MediaType.APPLICATION_JSON)
            .content(payload("sku-open", "Duplicate SKU", null, "USD", 1000,
                "2026-01-01T00:00:00Z", null)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("OFFER_SKU_CONFLICT"));

    mockMvc.perform(post("/api/v2/offers/{id}/price-versions/{pvId}/close", offerId, pvId)
            .header("Authorization", "Bearer " + merchantTwo)
            .header("If-Match", "\"2\"")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"effectiveTo\":\"2025-12-01T00:00:00Z\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("INVALID_PRICE_INTERVAL"));

    mockMvc.perform(post("/api/v2/offers/{id}/price-versions/{pvId}/close", offerId, pvId)
            .header("Authorization", "Bearer " + merchantTwo)
            .header("If-Match", "\"2\"")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"effectiveTo\":\"2026-06-01T00:00:00Z\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value(3));

    mockMvc.perform(post("/api/v2/offers/{id}/price-versions/{pvId}/close", offerId, pvId)
            .header("Authorization", "Bearer " + merchantTwo)
            .header("If-Match", "\"3\"")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"effectiveTo\":\"2026-07-01T00:00:00Z\"}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("PRICE_VERSION_ALREADY_CLOSED"));

    mockMvc.perform(post("/api/v2/offers/{id}/publish", offerId)
            .header("Authorization", "Bearer " + merchantTwo)
            .header("If-Match", "\"3\"")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"currency\":\"USD\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("INVALID_PRICE_INTERVAL"));

    mockMvc.perform(post("/api/v2/offers/{id}/publish", offerId)
            .header("Authorization", "Bearer " + merchantTwo)
            .header("If-Match", "\"99\""))
        .andExpect(status().isPreconditionFailed());

    mockMvc.perform(post("/api/v2/offers/{id}/publish", offerId)
            .header("Authorization", "Bearer " + merchantTwo)
            .header("If-Match", "\"3\"")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"currency\":\"USD\",\"unitPriceMinor\":1500,"
                + "\"effectiveFrom\":\"2026-06-01T00:00:00Z\",\"effectiveTo\":null}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.state").value("PUBLISHED"));

    mockMvc.perform(get("/api/v2/offers/{id}", offerId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sku").value("sku-open"));

    mockMvc.perform(get("/api/v2/offers/{id}", offerId)
            .header("Authorization", "Bearer " + merchantTwo))
        .andExpect(status().isOk());

    mockMvc.perform(get("/api/v2/offers/{id}", offerId)
            .header("Authorization", "Bearer " + merchantDefault))
        .andExpect(status().isNotFound());

    UUID emptyOfferId = UUID.randomUUID();
    jdbc.update("""
        INSERT INTO offer (id, business_id, product_id, sku, title, state, version)
        VALUES (?, ?, NULL, 'no-price-sku', 'No Price', 'DRAFT', 1)
        """, emptyOfferId, SECOND_BUSINESS_ID);
    mockMvc.perform(post("/api/v2/offers/{id}/publish", emptyOfferId)
            .header("Authorization", "Bearer " + merchantTwo))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("PRICE_VERSION_REQUIRED"));
  }

  @Test
  void compatibilityAdapterReflectsUpdatedPublishedPriceVersionInV1Products() throws Exception {
    String merchantDefault = createSession("MERCHANT", DEFAULT_BUSINESS_ID);
    JsonNode coffee = objectMapper.readTree(
        mockMvc.perform(get("/api/v1/products/daybreak-coffee"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString());
    UUID coffeeId = UUID.fromString(coffee.path("id").asText());

    JsonNode merchantOffer = objectMapper.readTree(
        mockMvc.perform(get("/api/v2/offers/{id}", coffeeId)
                .header("Authorization", "Bearer " + merchantDefault))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString());
    String pvId = merchantOffer.path("priceVersions").get(0).path("id").asText();
    String closeAt = "2026-12-01T00:00:00Z";

    mockMvc.perform(post("/api/v2/offers/{id}/price-versions/{pvId}/close", coffeeId, pvId)
            .header("Authorization", "Bearer " + merchantDefault)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"effectiveTo\":\"" + closeAt + "\"}"))
        .andExpect(status().isOk());

    mockMvc.perform(post("/api/v2/offers/{id}/publish", coffeeId)
            .header("Authorization", "Bearer " + merchantDefault)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"currency\":\"USD\",\"unitPriceMinor\":2150,"
                + "\"effectiveFrom\":\"" + closeAt + "\",\"effectiveTo\":null}"))
        .andExpect(status().isOk());

    mockMvc.perform(get("/api/v1/products/daybreak-coffee"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.priceMinor").value(2150))
        .andExpect(jsonPath("$.slug").value("daybreak-coffee"));

    assertThat(OfferService.intervalsOverlap(
        Instant.parse("2026-01-01T00:00:00Z"),
        Instant.parse("2026-02-01T00:00:00Z"),
        Instant.parse("2026-02-01T00:00:00Z"),
        Instant.parse("2026-03-01T00:00:00Z"))).isFalse();
    assertThat(OfferService.intervalsOverlap(
        Instant.parse("2026-03-01T00:00:00Z"),
        null,
        Instant.parse("2026-01-01T00:00:00Z"),
        Instant.parse("2026-02-01T00:00:00Z"))).isFalse();
    assertThat(OfferService.intervalsOverlap(
        Instant.parse("2026-01-01T00:00:00Z"),
        null,
        Instant.parse("2026-02-01T00:00:00Z"),
        null)).isTrue();
    assertThat(new PublishOfferRequest(null, null, null, null).hasPriceVersion()).isFalse();
    assertThat(new PublishOfferRequest(null, 100L, null, null).hasPriceVersion()).isTrue();
    assertThat(OfferService.parseIfMatchVersion("2")).isEqualTo(2L);
    assertThat(OfferService.parseIfMatchVersion("W/\"3\"")).isEqualTo(3L);
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> OfferService.parseIfMatchVersion("\""))
        .isInstanceOf(CommerceException.class);
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> OfferService.parseIfMatchVersion("\"1"))
        .isInstanceOf(CommerceException.class);
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> OfferService.parseIfMatchVersion("1\""))
        .isInstanceOf(CommerceException.class);
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> OfferService.parseIfMatchVersion("abc"))
        .isInstanceOf(CommerceException.class);
    org.assertj.core.api.Assertions.assertThatThrownBy(
        () -> offerService.listMerchantOffers(
            new SyntheticPrincipal(UUID.randomUUID(), SyntheticRole.MERCHANT, null), null))
        .isInstanceOf(CommerceException.class);

    UUID blankHeaderOffer = UUID.randomUUID();
    mockMvc.perform(put("/api/v2/offers/{id}", blankHeaderOffer)
            .header("Authorization", "Bearer " + merchantDefault)
            .header("If-Match", "   ")
            .contentType(MediaType.APPLICATION_JSON)
            .content(payload("blank-etag-sku", "Blank ETag", null, "USD", 500,
                "2026-01-01T00:00:00Z", null)))
        .andExpect(status().isCreated());
    mockMvc.perform(put("/api/v2/offers/{id}", blankHeaderOffer)
            .header("Authorization", "Bearer " + merchantDefault)
            .header("If-Match", "   ")
            .contentType(MediaType.APPLICATION_JSON)
            .content(payload("blank-etag-sku", "Blank ETag", null, "CAD", 500,
                "2026-01-01T00:00:00Z", null)))
        .andExpect(status().is(428));
    mockMvc.perform(post("/api/v2/offers/{id}/publish", blankHeaderOffer)
            .header("Authorization", "Bearer " + merchantDefault)
            .header("If-Match", "   ")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"currency\":\"USD\",\"unitPriceMinor\":600}"))
        .andExpect(status().isBadRequest());
    mockMvc.perform(post("/api/v2/offers/{id}/publish", blankHeaderOffer)
            .header("Authorization", "Bearer " + merchantDefault)
            .header("If-Match", "   ")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{}"))
        .andExpect(status().isOk());
  }

  @Test
  void coversRemainingOfferAuthorizationAndConflictPaths() throws Exception {
    String merchantDefault = createSession("MERCHANT", DEFAULT_BUSINESS_ID);
    String merchantTwo = createSession("MERCHANT", SECOND_BUSINESS_ID);
    String customerToken = createSession("CUSTOMER", null);
    UUID productId = UUID.fromString(
        objectMapper.readTree(mockMvc.perform(get("/api/v1/products/daybreak-coffee"))
            .andReturn().getResponse().getContentAsString()).path("id").asText());

    UUID linkedOffer = UUID.randomUUID();
    MvcResult linkedRes = mockMvc.perform(put("/api/v2/offers/{id}", linkedOffer)
            .header("Authorization", "Bearer " + merchantTwo)
            .contentType(MediaType.APPLICATION_JSON)
            .content(payload("linked-sku", "Linked Offer", productId, "CAD", 1990,
                "2026-01-01T00:00:00Z", null)))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.productId").value(productId.toString()))
        .andReturn();
    String openPvId = objectMapper.readTree(linkedRes.getResponse().getContentAsString())
        .path("priceVersions").get(0).path("id").asText();

    UUID secondOffer = UUID.randomUUID();
    mockMvc.perform(put("/api/v2/offers/{id}", secondOffer)
            .header("Authorization", "Bearer " + merchantTwo)
            .contentType(MediaType.APPLICATION_JSON)
            .content(payload("other-sku", "Other Offer", null, "CAD", 990,
                "2026-01-01T00:00:00Z", "2026-06-01T00:00:00Z")))
        .andExpect(status().isCreated());

    mockMvc.perform(put("/api/v2/offers/{id}", secondOffer)
            .header("Authorization", "Bearer " + merchantTwo)
            .header("If-Match", "1")
            .contentType(MediaType.APPLICATION_JSON)
            .content(payload("linked-sku", "Colliding SKU", null, "CAD", 990,
                "2026-06-01T00:00:00Z", null)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("OFFER_SKU_CONFLICT"));

    mockMvc.perform(put("/api/v2/offers/{id}", linkedOffer)
            .header("Authorization", "Bearer " + merchantTwo)
            .header("If-Match", "1")
            .contentType(MediaType.APPLICATION_JSON)
            .content(payload("linked-sku", "Linked Offer", productId, "CAD", 2100,
                "2026-02-01T00:00:00Z", null)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("PRICE_INTERVAL_OVERLAP"))
        .andExpect(jsonPath("$.details.conflictingInterval.effectiveTo").isEmpty());

    mockMvc.perform(get("/api/v2/offers/{id}", linkedOffer)
            .header("Authorization", "Bearer " + customerToken))
        .andExpect(status().isNotFound());
    mockMvc.perform(get("/api/v2/offers/{id}", linkedOffer)
            .header("Authorization", "Bearer " + merchantTwo))
        .andExpect(status().isOk());

    mockMvc.perform(post("/api/v2/offers/{id}/publish", UUID.randomUUID())
            .header("Authorization", "Bearer " + merchantTwo))
        .andExpect(status().isNotFound());
    mockMvc.perform(post("/api/v2/offers/{id}/publish", linkedOffer)
            .header("Authorization", "Bearer " + merchantDefault))
        .andExpect(status().isNotFound());
    mockMvc.perform(post("/api/v2/offers/{id}/publish", linkedOffer)
            .header("Authorization", "Bearer " + merchantTwo)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"currency\":\"CAD\",\"unitPriceMinor\":2200}"))
        .andExpect(status().isBadRequest());
    mockMvc.perform(post("/api/v2/offers/{id}/publish", linkedOffer)
            .header("Authorization", "Bearer " + merchantTwo)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"currency\":\"CAD\",\"unitPriceMinor\":2200,"
                + "\"effectiveFrom\":\"2026-01-01T00:00:00Z\"}"))
        .andExpect(status().isConflict());

    mockMvc.perform(post("/api/v2/offers/{id}/price-versions/{pvId}/close", UUID.randomUUID(), openPvId)
            .header("Authorization", "Bearer " + merchantTwo)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"effectiveTo\":\"2026-05-01T00:00:00Z\"}"))
        .andExpect(status().isNotFound());
    mockMvc.perform(post("/api/v2/offers/{id}/price-versions/{pvId}/close", linkedOffer, openPvId)
            .header("Authorization", "Bearer " + merchantDefault)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"effectiveTo\":\"2026-05-01T00:00:00Z\"}"))
        .andExpect(status().isNotFound());
    mockMvc.perform(post("/api/v2/offers/{id}/price-versions/{pvId}/close", linkedOffer, UUID.randomUUID())
            .header("Authorization", "Bearer " + merchantTwo)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"effectiveTo\":\"2026-05-01T00:00:00Z\"}"))
        .andExpect(status().isNotFound());
    mockMvc.perform(post("/api/v2/offers/{id}/price-versions/{pvId}/close", linkedOffer, openPvId)
            .header("Authorization", "Bearer " + merchantTwo)
            .header("If-Match", "99")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"effectiveTo\":\"2026-05-01T00:00:00Z\"}"))
        .andExpect(status().isPreconditionFailed());
  }

  private String createSession(String role, UUID businessId) throws Exception {
    String body = businessId == null
        ? "{\"role\":\"" + role + "\"}"
        : "{\"role\":\"" + role + "\",\"businessId\":\"" + businessId + "\"}";
    MvcResult result = mockMvc.perform(post("/api/v1/sessions")
            .contentType(MediaType.APPLICATION_JSON)
            .content(body))
        .andExpect(status().isCreated())
        .andReturn();
    return objectMapper.readTree(result.getResponse().getContentAsString())
        .path("session").path("token").asText();
  }

  private static String payload(
      String sku,
      String title,
      UUID productId,
      String currency,
      long priceMinor,
      String effectiveFrom,
      String effectiveTo) {
    String prodPart = productId == null ? "" : ",\"productId\":\"" + productId + "\"";
    String endPart = effectiveTo == null ? "null" : "\"" + effectiveTo + "\"";
    return "{\"sku\":\"" + sku + "\",\"title\":\"" + title + "\"" + prodPart
        + ",\"currency\":\"" + currency + "\",\"unitPriceMinor\":" + priceMinor
        + ",\"effectiveFrom\":\"" + effectiveFrom + "\",\"effectiveTo\":" + endPart + "}";
  }
}
