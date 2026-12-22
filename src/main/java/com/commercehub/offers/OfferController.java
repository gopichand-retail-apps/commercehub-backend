package com.commercehub.offers;

import com.commercehub.offers.OfferDtos.BusinessListResponse;
import com.commercehub.offers.OfferDtos.ClosePriceVersionRequest;
import com.commercehub.offers.OfferDtos.MerchantOfferListResponse;
import com.commercehub.offers.OfferDtos.MerchantOfferView;
import com.commercehub.offers.OfferDtos.PublishOfferRequest;
import com.commercehub.offers.OfferDtos.PublishedOfferListResponse;
import com.commercehub.offers.OfferDtos.UpsertOfferRequest;
import com.commercehub.offers.OfferService.UpsertResult;
import com.commercehub.security.SyntheticPrincipal;
import com.commercehub.security.SyntheticSessionService;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v2")
@Validated
public class OfferController {
  private final OfferService offers;
  private final SyntheticSessionService sessions;

  public OfferController(OfferService offers, SyntheticSessionService sessions) {
    this.offers = offers;
    this.sessions = sessions;
  }

  @GetMapping("/businesses")
  public ResponseEntity<BusinessListResponse> listBusinesses() {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(new BusinessListResponse(offers.listBusinesses()));
  }

  @GetMapping("/offers")
  public ResponseEntity<PublishedOfferListResponse> listPublishedOffers(
      @RequestParam(required = false) UUID businessId) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(new PublishedOfferListResponse(offers.listPublishedOffers(businessId)));
  }

  @GetMapping("/merchant/offers")
  public ResponseEntity<MerchantOfferListResponse> listMerchantOffers(
      @RequestHeader(value = "Authorization", required = false) String authorization,
      @RequestParam(required = false) UUID businessId) {
    SyntheticPrincipal principal = sessions.optionalPrincipal(authorization);
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(new MerchantOfferListResponse(offers.listMerchantOffers(principal, businessId)));
  }

  @GetMapping("/offers/{offerId}")
  public ResponseEntity<MerchantOfferView> getOffer(
      @PathVariable UUID offerId,
      @RequestHeader(value = "Authorization", required = false) String authorization) {
    SyntheticPrincipal principal = sessions.optionalPrincipal(authorization);
    MerchantOfferView offer = offers.getOffer(offerId, principal);
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .eTag("\"" + offer.version() + "\"")
        .body(offer);
  }

  @PutMapping("/offers/{offerId}")
  public ResponseEntity<MerchantOfferView> upsertOffer(
      @PathVariable UUID offerId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @RequestHeader(value = "Authorization", required = false) String authorization,
      @Valid @RequestBody UpsertOfferRequest request) {
    SyntheticPrincipal principal = sessions.optionalPrincipal(authorization);
    UpsertResult result = offers.upsertOffer(offerId, ifMatch, principal, request);
    HttpStatus status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
    return ResponseEntity.status(status)
        .cacheControl(CacheControl.noStore())
        .eTag("\"" + result.offer().version() + "\"")
        .body(result.offer());
  }

  @PostMapping("/offers/{offerId}/publish")
  public ResponseEntity<MerchantOfferView> publishOffer(
      @PathVariable UUID offerId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @RequestHeader(value = "Authorization", required = false) String authorization,
      @Valid @RequestBody(required = false) PublishOfferRequest request) {
    SyntheticPrincipal principal = sessions.optionalPrincipal(authorization);
    MerchantOfferView offer = offers.publishOffer(offerId, ifMatch, principal, request);
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .eTag("\"" + offer.version() + "\"")
        .body(offer);
  }

  @PostMapping("/offers/{offerId}/price-versions/{priceVersionId}/close")
  public ResponseEntity<MerchantOfferView> closePriceVersion(
      @PathVariable UUID offerId,
      @PathVariable UUID priceVersionId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @RequestHeader(value = "Authorization", required = false) String authorization,
      @Valid @RequestBody ClosePriceVersionRequest request) {
    SyntheticPrincipal principal = sessions.optionalPrincipal(authorization);
    MerchantOfferView offer = offers.closePriceVersion(
        offerId, priceVersionId, ifMatch, principal, request.effectiveTo());
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .eTag("\"" + offer.version() + "\"")
        .body(offer);
  }
}
