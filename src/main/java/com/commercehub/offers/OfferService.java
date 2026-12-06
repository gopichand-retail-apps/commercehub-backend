package com.commercehub.offers;

import com.commercehub.api.CommerceException;
import com.commercehub.offers.OfferDtos.BusinessView;
import com.commercehub.offers.OfferDtos.MerchantOfferView;
import com.commercehub.offers.OfferDtos.OfferState;
import com.commercehub.offers.OfferDtos.PriceVersionView;
import com.commercehub.offers.OfferDtos.PublishOfferRequest;
import com.commercehub.offers.OfferDtos.PublishedOfferView;
import com.commercehub.offers.OfferDtos.UpsertOfferRequest;
import com.commercehub.offers.OfferRepository.StoredOffer;
import com.commercehub.security.SyntheticPrincipal;
import com.commercehub.security.SyntheticRole;
import com.commercehub.security.SyntheticSessionService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class OfferService {
  private static final Logger LOGGER = LoggerFactory.getLogger(OfferService.class);

  private final OfferRepository offers;
  private final TransactionTemplate transactions;
  private final Clock clock;

  public OfferService(OfferRepository offers, TransactionTemplate transactions, Clock clock) {
    this.offers = offers;
    this.transactions = transactions;
    this.clock = clock;
  }

  public List<BusinessView> listBusinesses() {
    return offers.findBusinesses();
  }

  public List<PublishedOfferView> listPublishedOffers(UUID requestedBusinessId) {
    UUID businessId = requestedBusinessId != null ? requestedBusinessId : SyntheticSessionService.DEFAULT_BUSINESS_ID;
    offers.findBusinessById(businessId).orElseThrow(OfferService::businessNotFound);
    return offers.findPublishedOffers(businessId, clock.instant());
  }

  public List<MerchantOfferView> listMerchantOffers(SyntheticPrincipal principal, UUID requestedBusinessId) {
    SyntheticPrincipal merchant = requireMerchant(principal);
    if (requestedBusinessId != null && !requestedBusinessId.equals(merchant.businessId())) {
      throw offerNotFound();
    }
    return offers.findOffersByBusiness(merchant.businessId()).stream()
        .map(stored -> toMerchantView(stored, offers.findPriceVersions(stored.id())))
        .toList();
  }

  public MerchantOfferView getOffer(UUID offerId, SyntheticPrincipal principal) {
    StoredOffer stored = offers.findOfferById(offerId).orElseThrow(OfferService::offerNotFound);
    if (principal != null && principal.role() == SyntheticRole.MERCHANT) {
      if (!stored.businessId().equals(principal.businessId())) {
        throw offerNotFound();
      }
      return toMerchantView(stored, offers.findPriceVersions(stored.id()));
    }
    if (stored.state() != OfferState.PUBLISHED) {
      throw offerNotFound();
    }
    return toMerchantView(stored, offers.findPriceVersions(stored.id()));
  }

  public UpsertResult upsertOffer(
      UUID offerId, String ifMatch, SyntheticPrincipal principal, UpsertOfferRequest request) {
    SyntheticPrincipal merchant = requireMerchant(principal);
    validateInterval(request.effectiveFrom(), request.effectiveTo());
    String sku = request.sku().trim();
    String title = request.title().trim();
    String currency = request.currency().trim().toUpperCase(Locale.ROOT);
    if (request.productId() != null && !offers.productExists(request.productId())) {
      throw new CommerceException(HttpStatus.NOT_FOUND, "PRODUCT_NOT_FOUND", "Product was not found");
    }

    return transactions.execute(status -> upsertInTransaction(
        offerId, ifMatch, merchant, request, sku, title, currency));
  }

  public MerchantOfferView publishOffer(
      UUID offerId, String ifMatch, SyntheticPrincipal principal, PublishOfferRequest request) {
    SyntheticPrincipal merchant = requireMerchant(principal);
    boolean hasPrice = request != null && request.hasPriceVersion();
    if (hasPrice) {
      validatePublishPrice(request);
    }

    return transactions.execute(status -> {
      StoredOffer existing = offers.findOfferForUpdate(offerId).orElseThrow(OfferService::offerNotFound);
      if (!existing.businessId().equals(merchant.businessId())) {
        throw offerNotFound();
      }
      if (hasPrice) {
        String currency = request.currency().trim().toUpperCase(Locale.ROOT);
        assertNoOverlap(offerId, currency, request.effectiveFrom(), request.effectiveTo());
        assertOptionalIfMatch(ifMatch, existing.version());
        offers.insertPriceVersion(
            UUID.randomUUID(), offerId, currency, request.unitPriceMinor(),
            request.effectiveFrom(), request.effectiveTo());
      } else {
        assertOptionalIfMatch(ifMatch, existing.version());
      }
      List<PriceVersionView> versions = offers.findPriceVersions(offerId);
      if (versions.isEmpty()) {
        throw new CommerceException(
            HttpStatus.BAD_REQUEST, "PRICE_VERSION_REQUIRED", "Add a price version before publishing");
      }
      long nextVersion = existing.version() + 1;
      offers.updateOfferStateAndVersion(offerId, OfferState.PUBLISHED, nextVersion, clock.instant());
      StoredOffer updated = offers.findOfferById(offerId).orElseThrow();
      logOfferEvent("commercehub.offer.published", offerId, merchant.businessId(), updated.state(), nextVersion);
      return toMerchantView(updated, versions);
    });
  }

  public MerchantOfferView closePriceVersion(
      UUID offerId, UUID priceVersionId, String ifMatch, SyntheticPrincipal principal, Instant effectiveTo) {
    SyntheticPrincipal merchant = requireMerchant(principal);
    return transactions.execute(status -> {
      StoredOffer existing = offers.findOfferForUpdate(offerId).orElseThrow(OfferService::offerNotFound);
      if (!existing.businessId().equals(merchant.businessId())) {
        throw offerNotFound();
      }
      assertOptionalIfMatch(ifMatch, existing.version());
      PriceVersionView pv = offers.findPriceVersion(offerId, priceVersionId).orElseThrow(OfferService::offerNotFound);
      if (pv.effectiveTo() != null) {
        throw new CommerceException(
            HttpStatus.CONFLICT, "PRICE_VERSION_ALREADY_CLOSED", "Price version already has an end timestamp");
      }
      if (!effectiveTo.isAfter(pv.effectiveFrom())) {
        throw new CommerceException(
            HttpStatus.BAD_REQUEST, "INVALID_PRICE_INTERVAL", "Effective end must be after effective start");
      }
      offers.closePriceVersion(priceVersionId, effectiveTo);
      long nextVersion = existing.version() + 1;
      offers.bumpOfferVersion(offerId, nextVersion, clock.instant());
      StoredOffer updated = offers.findOfferById(offerId).orElseThrow();
      logOfferEvent(
          "commercehub.price_version.closed", offerId, merchant.businessId(), updated.state(), nextVersion);
      return toMerchantView(updated, offers.findPriceVersions(offerId));
    });
  }

  private UpsertResult upsertInTransaction(
      UUID offerId,
      String ifMatch,
      SyntheticPrincipal merchant,
      UpsertOfferRequest request,
      String sku,
      String title,
      String currency) {
    var existingOpt = offers.findOfferForUpdate(offerId);
    if (existingOpt.isEmpty()) {
      if (ifMatch != null && !ifMatch.isBlank() && !ifMatch.trim().equals("*")) {
        throw staleVersion();
      }
      try {
        offers.insertOffer(offerId, merchant.businessId(), request.productId(), sku, title, OfferState.DRAFT, 1L);
      } catch (DuplicateKeyException duplicate) {
        throw new CommerceException(
            HttpStatus.CONFLICT, "OFFER_SKU_CONFLICT", "An offer with that SKU already exists in this business");
      }
      offers.insertPriceVersion(
          UUID.randomUUID(), offerId, currency, request.unitPriceMinor(),
          request.effectiveFrom(), request.effectiveTo());
      StoredOffer created = offers.findOfferById(offerId).orElseThrow();
      logOfferEvent("commercehub.offer.created", offerId, merchant.businessId(), created.state(), 1L);
      return new UpsertResult(toMerchantView(created, offers.findPriceVersions(offerId)), true);
    }

    StoredOffer existing = existingOpt.get();
    if (!existing.businessId().equals(merchant.businessId())) {
      throw offerNotFound();
    }
    if (ifMatch == null || ifMatch.isBlank()) {
      throw new CommerceException(
          HttpStatus.PRECONDITION_REQUIRED, "PRECONDITION_REQUIRED", "If-Match header is required to update an offer");
    }
    long expectedVersion = parseIfMatchVersion(ifMatch);
    if (expectedVersion != existing.version()) {
      throw staleVersion();
    }
    assertNoOverlap(offerId, currency, request.effectiveFrom(), request.effectiveTo());
    long nextVersion = existing.version() + 1;
    try {
      offers.updateOfferDetails(offerId, request.productId(), sku, title, nextVersion, clock.instant());
    } catch (DuplicateKeyException duplicate) {
      throw new CommerceException(
          HttpStatus.CONFLICT, "OFFER_SKU_CONFLICT", "An offer with that SKU already exists in this business");
    }
    offers.insertPriceVersion(
        UUID.randomUUID(), offerId, currency, request.unitPriceMinor(),
        request.effectiveFrom(), request.effectiveTo());
    StoredOffer updated = offers.findOfferById(offerId).orElseThrow();
    logOfferEvent("commercehub.offer.updated", offerId, merchant.businessId(), updated.state(), nextVersion);
    return new UpsertResult(toMerchantView(updated, offers.findPriceVersions(offerId)), false);
  }

  private void assertNoOverlap(UUID offerId, String currency, Instant newFrom, Instant newTo) {
    List<PriceVersionView> existing = offers.findPriceVersionsByCurrency(offerId, currency);
    for (PriceVersionView candidate : existing) {
      if (intervalsOverlap(candidate.effectiveFrom(), candidate.effectiveTo(), newFrom, newTo)) {
        Map<String, Object> interval = new LinkedHashMap<>();
        interval.put("priceVersionId", candidate.id());
        interval.put("currency", candidate.currency());
        interval.put("effectiveFrom", candidate.effectiveFrom().toString());
        interval.put("effectiveTo", candidate.effectiveTo() == null ? null : candidate.effectiveTo().toString());
        throw new CommerceException(
            HttpStatus.CONFLICT,
            "PRICE_INTERVAL_OVERLAP",
            "An active price version already overlaps that interval",
            Map.of("conflictingInterval", interval));
      }
    }
  }

  static boolean intervalsOverlap(Instant aFrom, Instant aTo, Instant bFrom, Instant bTo) {
    boolean bStartsBeforeAEnds = aTo == null || bFrom.isBefore(aTo);
    boolean aStartsBeforeBEnds = bTo == null || aFrom.isBefore(bTo);
    return bStartsBeforeAEnds && aStartsBeforeBEnds;
  }

  private static void validateInterval(Instant effectiveFrom, Instant effectiveTo) {
    if (effectiveTo != null && !effectiveTo.isAfter(effectiveFrom)) {
      throw new CommerceException(
          HttpStatus.BAD_REQUEST, "INVALID_PRICE_INTERVAL", "Effective end must be after effective start");
    }
  }

  private static void validatePublishPrice(PublishOfferRequest request) {
    if (request.currency() == null || request.unitPriceMinor() == null || request.effectiveFrom() == null) {
      throw new CommerceException(
          HttpStatus.BAD_REQUEST,
          "INVALID_PRICE_INTERVAL",
          "Currency, unit price, and effective start are required together");
    }
    validateInterval(request.effectiveFrom(), request.effectiveTo());
  }

  private static void assertOptionalIfMatch(String ifMatch, long currentVersion) {
    if (ifMatch == null || ifMatch.isBlank()) {
      return;
    }
    if (parseIfMatchVersion(ifMatch) != currentVersion) {
      throw staleVersion();
    }
  }

  static long parseIfMatchVersion(String header) {
    String trimmed = header.trim();
    if (trimmed.startsWith("W/")) {
      trimmed = trimmed.substring(2).trim();
    }
    if (trimmed.startsWith("\"") && trimmed.endsWith("\"") && trimmed.length() >= 2) {
      trimmed = trimmed.substring(1, trimmed.length() - 1);
    }
    try {
      long version = Long.parseLong(trimmed);
      if (version <= 0) {
        throw new NumberFormatException("Non-positive version");
      }
      return version;
    } catch (NumberFormatException ex) {
      throw new CommerceException(
          HttpStatus.BAD_REQUEST, "INVALID_IF_MATCH", "Provide a valid positive numeric ETag in If-Match");
    }
  }

  private static SyntheticPrincipal requireMerchant(SyntheticPrincipal principal) {
    if (principal == null) {
      throw new CommerceException(
          HttpStatus.UNAUTHORIZED, "SESSION_REQUIRED", "A local synthetic session is required");
    }
    if (principal.role() != SyntheticRole.MERCHANT || principal.businessId() == null) {
      throw new CommerceException(
          HttpStatus.FORBIDDEN, "ROLE_FORBIDDEN", "Only an authorized merchant session can manage offers");
    }
    return principal;
  }

  private static MerchantOfferView toMerchantView(StoredOffer stored, List<PriceVersionView> versions) {
    return new MerchantOfferView(
        stored.id(), stored.businessId(), stored.productId(),
        stored.sku(), stored.title(), stored.state(), stored.version(), versions);
  }

  private static CommerceException offerNotFound() {
    return new CommerceException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Offer was not found");
  }

  private static CommerceException businessNotFound() {
    return new CommerceException(HttpStatus.NOT_FOUND, "BUSINESS_NOT_FOUND", "Business was not found");
  }

  private static CommerceException staleVersion() {
    return new CommerceException(
        HttpStatus.PRECONDITION_FAILED, "STALE_OFFER_VERSION", "Offer was modified by another update");
  }

  private static void logOfferEvent(
      String eventName, UUID offerId, UUID businessId, OfferState state, long version) {
    LOGGER.atInfo()
        .addKeyValue("eventName", eventName)
        .addKeyValue("entityType", "offer")
        .addKeyValue("entityIdHash", hash(offerId.toString()))
        .addKeyValue("businessIdHash", hash(businessId.toString()))
        .addKeyValue("state", state.name())
        .addKeyValue("version", version)
        .log("Offer state updated");
  }

  private static String hash(String value) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 is unavailable", exception);
    }
  }

  public record UpsertResult(MerchantOfferView offer, boolean created) {}
}
