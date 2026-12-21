package com.zukx.shared.http;

import io.vertx.ext.web.RoutingContext;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

@Provider
public class ApiErrorMapper implements ExceptionMapper<Exception> {
  public static final String CORRELATION_ID = "zukx.correlationId";
  public static final String OPERATION = "zukx.operation";
  private static final Logger LOG = Logger.getLogger(ApiErrorMapper.class.getPackageName());

  @Inject RoutingContext context;

  @Override
  public Response toResponse(Exception exception) {
    int status =
        exception instanceof WebApplicationException web ? web.getResponse().getStatus() : 500;
    Map<String, String> fields = null;
    if (exception instanceof ValidationException validation) {
      fields = validation.fields;
    } else if (exception instanceof LimitException limit) {
      fields = limit.fields;
    }
    Response response = response(status, context, fields);
    if (exception
        instanceof com.zukx.features.engagement.api.EngagementErrors.RateLimitedException limited) {
      return Response.fromResponse(response)
          .header("Retry-After", limited.retryAfterSeconds())
          .build();
    }
    return response;
  }

  public static Response response(int status, RoutingContext context) {
    return response(status, context, null);
  }

  private static Response response(int status, RoutingContext context, Map<String, String> fields) {
    ErrorDetail details =
        switch (status) {
          case 400 -> new ErrorDetail("INVALID_REQUEST", "The request is invalid.");
          case 401 -> new ErrorDetail("UNAUTHENTICATED", "Sign in to continue.");
          case 403 -> new ErrorDetail("FORBIDDEN", "The request was blocked.");
          case 404 -> new ErrorDetail("NOT_FOUND", "The requested resource was not found.");
          case 405 -> new ErrorDetail("METHOD_NOT_ALLOWED", "This action is unavailable.");
          case 409 -> new ErrorDetail("CONFLICT", "The request conflicts with the current state.");
          case 412 -> new ErrorDetail("STALE_REVISION", "A newer revision is available.");
          case 413 -> new ErrorDetail("PAYLOAD_TOO_LARGE", "The request is too large.");
          case 415 -> new ErrorDetail("UNSUPPORTED_MEDIA_TYPE", "This media type is unsupported.");
          case 422 ->
              new ErrorDetail("VALIDATION_FAILED", "Check the submitted values and try again.");
          case 428 -> new ErrorDetail("REVISION_REQUIRED", "A current revision is required.");
          case 429 -> new ErrorDetail("RATE_LIMITED", "Wait a moment and try again.");
          case 503 ->
              new ErrorDetail("BACKEND_UNAVAILABLE", "The service is temporarily unavailable.");
          default -> new ErrorDetail("INTERNAL_ERROR", "The request could not be completed.");
        };
    if (details.code().equals("INTERNAL_ERROR")) {
      status = 500;
    }
    String correlationId = correlationId(context);
    String operation = context.get(OPERATION, "request");
    LOG.warning(
        "operation=" + operation + " code=" + details.code() + " correlationId=" + correlationId);
    return Response.status(status)
        .type(MediaType.APPLICATION_JSON_TYPE)
        .header("Cache-Control", "no-store")
        .header("X-Correlation-Id", correlationId)
        .entity(new ErrorResponse(details.code(), details.message(), correlationId, fields))
        .build();
  }

  public static String correlationId(RoutingContext context) {
    String current = context.get(CORRELATION_ID);
    if (current != null) {
      return current;
    }
    String id = UUID.randomUUID().toString();
    context.put(CORRELATION_ID, id);
    return id;
  }

  private record ErrorDetail(String code, String message) {}

  @com.fasterxml.jackson.annotation.JsonInclude(
      com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
  public record ErrorResponse(
      String code, String message, String correlationId, Map<String, String> fieldErrors) {}

  public static final class ValidationException extends WebApplicationException {
    private final Map<String, String> fields;

    public ValidationException(Map<String, String> fields) {
      super(422);
      this.fields = Map.copyOf(fields);
    }

    public Map<String, String> fields() {
      return fields;
    }
  }

  /** A {@code 409} for an account limit, with a message that says which one. */
  public static final class LimitException extends WebApplicationException {
    private final Map<String, String> fields;

    public LimitException(Map<String, String> fields) {
      super(409);
      this.fields = Map.copyOf(fields);
    }
  }
}
