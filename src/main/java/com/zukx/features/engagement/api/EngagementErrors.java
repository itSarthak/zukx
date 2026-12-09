package com.zukx.features.engagement.api;

import jakarta.ws.rs.WebApplicationException;
import java.util.Map;

/**
 * Engagement failures. Every error is a status-only {@link WebApplicationException}; the shared
 * {@code ApiErrorMapper} turns it into the safe body and logs the operation, error code, and
 * correlation ID. Nothing here accepts user text, so it cannot reach a log line.
 */
public final class EngagementErrors {
  private EngagementErrors() {}

  public static WebApplicationException notFound() {
    return new WebApplicationException(404);
  }

  public static WebApplicationException conflict() {
    return new WebApplicationException(409);
  }

  public static WebApplicationException invalid(String field, String message) {
    return new com.zukx.shared.http.ApiErrorMapper.ValidationException(Map.of(field, message));
  }

  public static WebApplicationException rateLimited(long retryAfterSeconds) {
    return new RateLimitedException(retryAfterSeconds);
  }

  /** A {@code 429} that carries the seconds a client should wait. */
  public static final class RateLimitedException extends WebApplicationException {
    private final long retryAfterSeconds;

    RateLimitedException(long retryAfterSeconds) {
      super(429);
      this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
    }

    public long retryAfterSeconds() {
      return retryAfterSeconds;
    }
  }
}
