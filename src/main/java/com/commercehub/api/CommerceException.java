package com.commercehub.api;

import java.util.Map;
import org.springframework.http.HttpStatus;

public class CommerceException extends RuntimeException {
  private final HttpStatus status;
  private final String code;
  private final Map<String, Object> details;

  public CommerceException(HttpStatus status, String code, String message) {
    this(status, code, message, null);
  }

  public CommerceException(HttpStatus status, String code, String message, Map<String, Object> details) {
    super(message);
    this.status = status;
    this.code = code;
    this.details = details;
  }

  public HttpStatus status() {
    return status;
  }

  public String code() {
    return code;
  }

  public Map<String, Object> details() {
    return details;
  }
}
