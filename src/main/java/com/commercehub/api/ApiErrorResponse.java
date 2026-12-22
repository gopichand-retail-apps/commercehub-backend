package com.commercehub.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Map;

public record ApiErrorResponse(
    String code,
    String message,
    String requestId,
    @JsonInclude(JsonInclude.Include.NON_NULL) Map<String, Object> details) {
  public ApiErrorResponse(String code, String message, String requestId) {
    this(code, message, requestId, null);
  }
}
