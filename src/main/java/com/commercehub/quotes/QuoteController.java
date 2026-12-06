package com.commercehub.quotes;

import com.commercehub.order.CommerceRequests;
import com.commercehub.order.CommerceResponses.QuoteResponse;
import com.commercehub.order.CommerceService;
import com.commercehub.security.SyntheticPrincipal;
import com.commercehub.security.SyntheticSessionService;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v2/quotes")
@Validated
public class QuoteController {
  private final CommerceService commerce;
  private final SyntheticSessionService sessions;

  public QuoteController(CommerceService commerce, SyntheticSessionService sessions) {
    this.commerce = commerce;
    this.sessions = sessions;
  }

  @PostMapping
  public ResponseEntity<QuoteResponse> create(
      @RequestHeader(value = "Authorization", required = false) String authorization,
      @Valid @RequestBody CommerceRequests.Order request) {
    SyntheticPrincipal principal = sessions.optionalPrincipal(authorization);
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(commerce.quote(request, principal));
  }
}
