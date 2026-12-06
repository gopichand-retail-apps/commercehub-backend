package com.commercehub.offers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:ch01_offers;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
    "commercehub.rate-limit.max-requests=1000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ScopedOffersApiTest {
  private static final UUID DEFAULT_BUSINESS_ID = UUID.fromString("11111111-1111-4111-8111-111111111101");
  private static final UUID SECOND_BUSINESS_ID = UUID.fromString("11111111-1111-4111-8111-111111111102");

  @Autowired
  private MockMvc mockMvc;

  @Autowired
  private ObjectMapper objectMapper;

  @Test
  void keepsDraftsHiddenAndPublishesScopedOffersWithVersionedPricesAndAdjacentIntervals() throws Exception {
    String merchantOne = createSession("MERCHANT", DEFAULT_BUSINESS_ID);
    String merchantTwo = createSession("MERCHANT", SECOND_BUSINESS_ID);
    String customerToken = createSession("CUSTOMER", null);
    UUID offerId = UUID.randomUUID();

    mockMvc.perform(put("/api/v2/offers/{id}", offerId)
            .contentType(MediaType.APPLICATION_JSON)
            .content(offerPayload("harbor-kettle", "Harbor Kettle", "CAD", 4200,
                "2026-01-01T00:00:00Z", "2026-06-01T00:00:00Z")))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value("SESSION_REQUIRED"));

    mockMvc.perform(put("/api/v2/offers/{id}", offerId)
            .header("Authorization", "Bearer " + customerToken)
            .contentType(MediaType.APPLICATION_JSON)
            .content(offerPayload("harbor-kettle", "Harbor Kettle", "CAD", 4200,
                "2026-01-01T00:00:00Z", "2026-06-01T00:00:00Z")))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("ROLE_FORBIDDEN"));

    MvcResult created = mockMvc.perform(put("/api/v2/offers/{id}", offerId)
            .header("Authorization", "Bearer " + merchantTwo)
            .contentType(MediaType.APPLICATION_JSON)
            .content(offerPayload("harbor-kettle", "Harbor Kettle", "CAD", 4200,
                "2026-01-01T00:00:00Z", "2027-01-01T00:00:00Z")))
        .andExpect(status().isCreated())
        .andExpect(header().string("ETag", "\"1\""))
        .andExpect(jsonPath("$.state").value("DRAFT"))
        .andExpect(jsonPath("$.businessId").value(SECOND_BUSINESS_ID.toString()))
        .andReturn();
    assertThat(
        objectMapper.readTree(created.getResponse().getContentAsString()).path("version").asLong())
        .isEqualTo(1L);

    mockMvc.perform(get("/api/v2/offers").queryParam("businessId", SECOND_BUSINESS_ID.toString()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.offers.length()").value(0));

    mockMvc.perform(get("/api/v2/offers/{id}", offerId))
        .andExpect(status().isNotFound());

    mockMvc.perform(get("/api/v2/offers/{id}", offerId)
            .header("Authorization", "Bearer " + merchantOne))
        .andExpect(status().isNotFound());

    mockMvc.perform(put("/api/v2/offers/{id}", offerId)
            .header("Authorization", "Bearer " + merchantOne)
            .header("If-Match", "\"1\"")
            .contentType(MediaType.APPLICATION_JSON)
            .content(offerPayload("harbor-kettle", "Hijacked", "CAD", 100,
                "2027-01-01T00:00:00Z", null)))
        .andExpect(status().isNotFound());

    mockMvc.perform(put("/api/v2/offers/{id}", offerId)
            .header("Authorization", "Bearer " + merchantTwo)
            .header("If-Match", "\"99\"")
            .contentType(MediaType.APPLICATION_JSON)
            .content(offerPayload("harbor-kettle", "Harbor Kettle", "CAD", 4500,
                "2027-01-01T00:00:00Z", null)))
        .andExpect(status().isPreconditionFailed())
        .andExpect(jsonPath("$.code").value("STALE_OFFER_VERSION"));

    mockMvc.perform(put("/api/v2/offers/{id}", offerId)
            .header("Authorization", "Bearer " + merchantTwo)
            .header("If-Match", "\"1\"")
            .contentType(MediaType.APPLICATION_JSON)
            .content(offerPayload("harbor-kettle", "Harbor Kettle", "CAD", 4500,
                "2026-06-01T00:00:00Z", "2027-06-01T00:00:00Z")))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("PRICE_INTERVAL_OVERLAP"))
        .andExpect(jsonPath("$.details.conflictingInterval.effectiveFrom").value("2026-01-01T00:00:00Z"));

    mockMvc.perform(put("/api/v2/offers/{id}", offerId)
            .header("Authorization", "Bearer " + merchantTwo)
            .header("If-Match", "\"1\"")
            .contentType(MediaType.APPLICATION_JSON)
            .content(offerPayload("harbor-kettle", "Harbor Kettle", "CAD", 4500,
                "2027-01-01T00:00:00Z", "2027-06-01T00:00:00Z")))
        .andExpect(status().isOk())
        .andExpect(header().string("ETag", "\"2\""))
        .andExpect(jsonPath("$.priceVersions.length()").value(2));

    mockMvc.perform(post("/api/v2/offers/{id}/publish", offerId)
            .header("Authorization", "Bearer " + merchantTwo)
            .header("If-Match", "\"2\""))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.state").value("PUBLISHED"))
        .andExpect(jsonPath("$.version").value(3));

    mockMvc.perform(get("/api/v2/offers").queryParam("businessId", SECOND_BUSINESS_ID.toString()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.offers.length()").value(1))
        .andExpect(jsonPath("$.offers[0].title").value("Harbor Kettle"))
        .andExpect(jsonPath("$.offers[0].currency").value("CAD"))
        .andExpect(jsonPath("$.offers[0].unitPriceMinor").value(4200));

    mockMvc.perform(get("/api/v2/offers").queryParam("businessId", DEFAULT_BUSINESS_ID.toString()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.offers.length()").value(8));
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
    JsonNode node = objectMapper.readTree(result.getResponse().getContentAsString());
    return node.path("session").path("token").asText();
  }

  private static String offerPayload(
      String sku, String title, String currency, long priceMinor, String effectiveFrom, String effectiveTo) {
    String endPart = effectiveTo == null ? "null" : "\"" + effectiveTo + "\"";
    return "{\"sku\":\"" + sku + "\",\"title\":\"" + title + "\",\"currency\":\"" + currency
        + "\",\"unitPriceMinor\":" + priceMinor + ",\"effectiveFrom\":\"" + effectiveFrom
        + "\",\"effectiveTo\":" + endPart + "}";
  }
}
