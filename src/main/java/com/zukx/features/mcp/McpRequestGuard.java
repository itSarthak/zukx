package com.zukx.features.mcp;

import com.zukx.features.engagement.api.EngagementErrors.RateLimitedException;
import com.zukx.features.mcp.auth.McpCaller;
import io.quarkus.runtime.configuration.MemorySize;
import io.quarkus.vertx.http.runtime.filters.Filters;
import io.quarkus.vertx.http.runtime.security.QuarkusHttpUser;
import io.vertx.core.Handler;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.util.Set;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Bounds what an agent can make the server hold. The MCP library accepts any request the global
 * limits allow and keeps what a handshake sends, so the bounds are applied here, to the MCP
 * endpoint only and after authentication.
 */
@ApplicationScoped
public class McpRequestGuard {
  private static final String ENDPOINT = "/mcp";
  // Behind Quarkus authorization (100), so only a request with a valid token gets this far.
  private static final int ADMIT = 50;
  private static final int INSPECT = 40;

  /**
   * A handshake or subscription is kept for as long as it lives; real ones are a few hundred bytes.
   */
  private static final int KEPT_BODY_BYTES = 16 * 1024;

  private static final Set<String> KEPT_METHODS = Set.of("initialize", "subscriptions/listen");

  @Inject McpRateLimiter limiter;

  private final long bodyLimit;
  private final Handler<RoutingContext> body;

  McpRequestGuard(
      @ConfigProperty(name = "zukx.mcp.limit.body-size", defaultValue = "2M") MemorySize bodySize) {
    this.bodyLimit = bodySize.asLongValue();
    this.body = BodyHandler.create().setHandleFileUploads(false).setBodyLimit(bodyLimit);
  }

  void register(@Observes Filters filters) {
    filters.register(this::admit, ADMIT);
    filters.register(this::inspect, INSPECT);
  }

  private static boolean guarded(RoutingContext context) {
    String path = context.normalizedPath();
    return path.equals(ENDPOINT) || path.startsWith(ENDPOINT + "/");
  }

  private void admit(RoutingContext context) {
    if (!guarded(context) || !(context.user() instanceof QuarkusHttpUser user)) {
      context.next();
      return;
    }
    var caller = McpCaller.of(user.getSecurityIdentity());
    try {
      limiter.check(caller.account(), McpRateLimiter.Kind.REQUEST);
    } catch (RateLimitedException limited) {
      tooMany(context, limited.retryAfterSeconds());
      return;
    }
    String length = context.request().getHeader("Content-Length");
    if (length != null && Long.parseLong(length) > bodyLimit) {
      context.response().putHeader("Connection", "close");
      refuse(context, 413);
      return;
    }
    // Reads the body now, counting a chunked one as it arrives; the library's reader then skips it.
    body.handle(context);
  }

  private void inspect(RoutingContext context) {
    if (guarded(context) && keptTooLarge(context)) {
      refuse(context, 413);
      return;
    }
    context.next();
  }

  private static boolean keptTooLarge(RoutingContext context) {
    var buffer = context.body() == null ? null : context.body().buffer();
    if (buffer == null || buffer.length() <= KEPT_BODY_BYTES) {
      return false;
    }
    JsonObject message = message(context);
    return message != null && KEPT_METHODS.contains(String.valueOf(message.getValue("method")));
  }

  /** The body as a JSON object, or null; the library answers for anything else. */
  private static JsonObject message(RoutingContext context) {
    try {
      return context.body().asJsonObject();
    } catch (RuntimeException notAnObject) {
      return null;
    }
  }

  private static void tooMany(RoutingContext context, long seconds) {
    context.response().putHeader("Retry-After", Long.toString(seconds));
    refuse(context, 429);
  }

  private static void refuse(RoutingContext context, int status) {
    // Let an unread body drain; resuming a finished one is an error.
    if (!context.request().isEnded()) {
      context.request().resume();
    }
    context.response().setStatusCode(status).end();
  }
}
