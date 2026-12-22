package com.commercehub.offers;

import static org.assertj.core.api.Assertions.assertThat;

import com.commercehub.api.CommerceException;
import com.commercehub.security.SyntheticPrincipal;
import com.commercehub.security.SyntheticRole;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(properties = {"commercehub.rate-limit.max-requests=1000"})
@ActiveProfiles("test")
@DirtiesContext
class ScopedOffersConcurrencyPostgresTest {
  private static final UUID DEFAULT_BUSINESS_ID = UUID.fromString("11111111-1111-4111-8111-111111111101");
  private static EmbeddedPostgres postgres;

  @Autowired
  private OfferService offers;

  @DynamicPropertySource
  static void postgres(DynamicPropertyRegistry properties) throws Exception {
    Path root = Path.of("target", "ch-offers-pg", UUID.randomUUID().toString()).toAbsolutePath();
    Files.createDirectories(root.resolve("native"));
    postgres = EmbeddedPostgres.builder()
        .setPort(17433)
        .setDataDirectory(root.resolve("data"))
        .setOverrideWorkingDirectory(root.resolve("native").toFile())
        .setCleanDataDirectory(false)
        .setServerConfig("listen_addresses", "127.0.0.1")
        .start();
    properties.add("spring.datasource.url", () -> "jdbc:postgresql://127.0.0.1:17433/postgres");
    properties.add("spring.datasource.username", () -> "postgres");
    properties.add("spring.datasource.password", () -> "");
    properties.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
  }

  @AfterAll
  static void closePostgres() throws Exception {
    if (postgres != null) {
      postgres.close();
    }
  }

  @Test
  void twoSimultaneousOverlappingPublishesYieldExactlyOneWinnerOnPostgres() throws Exception {
    SyntheticPrincipal merchant = new SyntheticPrincipal(
        UUID.randomUUID(), SyntheticRole.MERCHANT, DEFAULT_BUSINESS_ID);
    UUID offerId = UUID.randomUUID();
    offers.upsertOffer(offerId, null, merchant, new OfferDtos.UpsertOfferRequest(
        "pg-race-sku-" + offerId.toString().substring(0, 8),
        "PG Race Item",
        null,
        "USD",
        1900L,
        Instant.parse("2026-01-01T00:00:00Z"),
        Instant.parse("2026-06-01T00:00:00Z")));

    var pool = Executors.newFixedThreadPool(2);
    try {
      var barrier = new CyclicBarrier(2);
      Callable<Boolean> publishOne = () -> {
        barrier.await(5, TimeUnit.SECONDS);
        try {
          offers.publishOffer(offerId, null, merchant, new OfferDtos.PublishOfferRequest(
              "USD", 2100L,
              Instant.parse("2026-06-01T00:00:00Z"),
              Instant.parse("2026-09-01T00:00:00Z")));
          return true;
        } catch (CommerceException ex) {
          assertThat(ex.code()).isEqualTo("PRICE_INTERVAL_OVERLAP");
          return false;
        }
      };
      Callable<Boolean> publishTwo = () -> {
        barrier.await(5, TimeUnit.SECONDS);
        try {
          offers.publishOffer(offerId, null, merchant, new OfferDtos.PublishOfferRequest(
              "USD", 2200L,
              Instant.parse("2026-07-01T00:00:00Z"),
              Instant.parse("2026-10-01T00:00:00Z")));
          return true;
        } catch (CommerceException ex) {
          assertThat(ex.code()).isEqualTo("PRICE_INTERVAL_OVERLAP");
          return false;
        }
      };
      List<Future<Boolean>> results = pool.invokeAll(List.of(publishOne, publishTwo));
      long winners = results.stream().filter(f -> {
        try {
          return f.get();
        } catch (Exception e) {
          throw new IllegalStateException(e);
        }
      }).count();
      assertThat(winners).isEqualTo(1L);
    } finally {
      pool.shutdownNow();
    }
  }
}
