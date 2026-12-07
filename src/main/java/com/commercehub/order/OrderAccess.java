package com.commercehub.order;

import com.commercehub.api.CommerceException;
import com.commercehub.order.OrderRepository.StoredOrder;
import com.commercehub.security.SyntheticPrincipal;
import com.commercehub.security.SyntheticRole;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;

final class OrderAccess {
  private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{8,128}");
  private static final Pattern ACCESS_KEY = Pattern.compile("[A-Za-z0-9_-]{43}");

  private OrderAccess() {}

  static void assertMatchingHash(StoredOrder existing, String requestHash, boolean matchedByQuote) {
    if (!existing.requestHash().equals(requestHash)) {
      throw matchedByQuote
          ? new CommerceException(
              HttpStatus.CONFLICT, "QUOTE_MISMATCH", "Cart items changed relative to the submitted quote")
          : new CommerceException(
              HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "That key was used for a different demo order");
    }
  }

  static Map<UUID, Integer> normalizeItems(CommerceRequests.Order request) {
    if (request == null || request.items() == null || request.items().isEmpty()) {
      throw new CommerceException(HttpStatus.BAD_REQUEST, "INVALID_ITEMS", "Add an item before checkout");
    }

    Map<UUID, Integer> quantities = new TreeMap<>();
    request.items().forEach(item -> quantities.merge(item.productId(), item.quantity(), Math::addExact));
    if (quantities.values().stream().anyMatch(quantity -> quantity > 20)) {
      throw new CommerceException(HttpStatus.BAD_REQUEST, "INVALID_QUANTITY", "The quantity limit is 20 per product");
    }
    return quantities;
  }

  static String requestFingerprint(
      UUID businessId, Map<UUID, Integer> quantities, String promoCode, UUID quoteId) {
    String items = quantities.entrySet().stream()
        .map(item -> item.getKey() + ":" + item.getValue())
        .collect(Collectors.joining(","));
    String promo = promoCode == null ? "" : promoCode.trim().toUpperCase(Locale.ROOT);
    String base = items + "|" + promo;
    if (businessId == null && quoteId == null) {
      return base;
    }
    return base + "|" + (businessId == null ? "" : businessId) + "|" + (quoteId == null ? "" : quoteId);
  }

  static void validateHeaders(
      String idempotencyKey,
      String accessKey,
      SyntheticPrincipal principal) {
    if (idempotencyKey == null || !IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) {
      throw new CommerceException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "Provide a valid request key");
    }
    requireCustomer(principal);
    if (principal == null && !isAccessKey(accessKey)) {
      throw new CommerceException(
          HttpStatus.BAD_REQUEST,
          "ORDER_ACCESS_KEY_REQUIRED",
          "Refresh checkout and try again");
    }
  }

  static boolean isAccessKey(String accessKey) {
    return accessKey != null && ACCESS_KEY.matcher(accessKey).matches();
  }

  private static void assertAccessKey(StoredOrder order, String accessKey) {
    byte[] stored = order.accessTokenHash().getBytes(StandardCharsets.US_ASCII);
    byte[] submitted = hash(accessKey).getBytes(StandardCharsets.US_ASCII);
    if (!MessageDigest.isEqual(stored, submitted)) {
      throw orderNotFound();
    }
  }

  static void assertOwner(
      StoredOrder order,
      String accessKey,
      SyntheticPrincipal principal) {
    if (principal != null) {
      if (!principal.id().equals(order.ownerSessionId())) {
        throw orderNotFound();
      }
      return;
    }
    if (order.ownerSessionId() != null || !isAccessKey(accessKey)) {
      throw orderNotFound();
    }
    assertAccessKey(order, accessKey);
  }

  static void requireCustomer(SyntheticPrincipal principal) {
    if (principal != null && principal.role() != SyntheticRole.CUSTOMER) {
      throw new CommerceException(
          HttpStatus.FORBIDDEN,
          "ROLE_FORBIDDEN",
          "This demo order workflow is available to the customer role only");
    }
  }

  static String hash(String value) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
      StringBuilder hexadecimal = new StringBuilder(digest.length * 2);
      for (byte item : digest) {
        hexadecimal.append(String.format("%02x", item));
      }
      return hexadecimal.toString();
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 is unavailable", exception);
    }
  }

  static CommerceException orderNotFound() {
    return new CommerceException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order was not found");
  }
}
