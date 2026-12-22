package com.commercehub.inventory;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ExternalStockHoldPort {
  /** Acquire at most one hold per order ID and return a pending outcome on timeout. */
  HoldOutcome acquireHold(HoldRequest request, Duration timeout);

  /** Empty means the adapter verified no hold exists. An unknown outcome stays pending. */
  Optional<HoldOutcome> queryHold(UUID orderId, UUID businessId, Duration timeout);

  record HoldRequest(UUID orderId, UUID businessId, List<HoldItem> items) {}

  record HoldItem(UUID productId, int quantity) {}

  enum HoldStatus {
    CONFIRMED,
    PENDING,
    FAILED
  }

  record HoldOutcome(HoldStatus status, String reason) {
    public static HoldOutcome confirmed() {
      return new HoldOutcome(HoldStatus.CONFIRMED, null);
    }

    public static HoldOutcome pending(String reason) {
      return new HoldOutcome(HoldStatus.PENDING, reason);
    }

    public static HoldOutcome failed(String reason) {
      return new HoldOutcome(HoldStatus.FAILED, reason);
    }
  }
}
