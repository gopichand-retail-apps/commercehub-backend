package com.commercehub.security;

import java.util.UUID;

public record SyntheticPrincipal(UUID id, SyntheticRole role, UUID businessId) {
  public SyntheticPrincipal(UUID id, SyntheticRole role) {
    this(id, role, null);
  }
}
