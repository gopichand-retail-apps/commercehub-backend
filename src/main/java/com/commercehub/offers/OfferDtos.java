package com.commercehub.offers;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;

public final class OfferDtos {
  private OfferDtos() {}

  public enum StockAuthority {
    LOCAL,
    EXTERNAL
  }

  public enum OfferState {
    DRAFT,
    PUBLISHED,
    ARCHIVED
  }

  public record BusinessView(UUID id, String slug, String name, StockAuthority stockAuthority) {}

  public record BusinessListResponse(List<BusinessView> businesses) {}

  public record PriceVersionView(
      UUID id,
      String currency,
      long unitPriceMinor,
      Instant effectiveFrom,
      Instant effectiveTo) {}

  public record PublishedOfferView(
      UUID id,
      UUID businessId,
      UUID productId,
      String sku,
      String title,
      OfferState state,
      long version,
      UUID priceVersionId,
      String currency,
      long unitPriceMinor,
      Instant effectiveFrom,
      Instant effectiveTo,
      Integer stockQuantity) {}

  public record PublishedOfferListResponse(List<PublishedOfferView> offers) {}

  public record MerchantOfferView(
      UUID id,
      UUID businessId,
      UUID productId,
      String sku,
      String title,
      OfferState state,
      long version,
      List<PriceVersionView> priceVersions) {}

  public record MerchantOfferListResponse(List<MerchantOfferView> offers) {}

  public record UpsertOfferRequest(
      @NotBlank @Size(max = 120) String sku,
      @NotBlank @Size(max = 160) String title,
      UUID productId,
      @NotBlank @Pattern(regexp = "^[A-Z]{3}$") String currency,
      @NotNull @Min(0) Long unitPriceMinor,
      @NotNull Instant effectiveFrom,
      Instant effectiveTo) {}

  public record PublishOfferRequest(
      @Pattern(regexp = "^[A-Z]{3}$") String currency,
      @Min(0) Long unitPriceMinor,
      Instant effectiveFrom,
      Instant effectiveTo) {
    public boolean hasPriceVersion() {
      return Stream.of(currency, unitPriceMinor, effectiveFrom, effectiveTo)
          .anyMatch(Objects::nonNull);
    }
  }

  public record ClosePriceVersionRequest(@NotNull Instant effectiveTo) {}
}
