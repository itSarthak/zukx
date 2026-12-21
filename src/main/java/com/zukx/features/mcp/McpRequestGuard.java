package com.zukx.features.mcp;

import com.zukx.features.engagement.api.EngagementErrors.RateLimitedException;
import com.zukx.features.mcp.auth.McpCaller;
import io.quarkiverse.mcp.server.ToolManager;
import io.quarkiverse.mcp.server.runtime.ConnectionManager;
import io.quarkus.runtime.configuration.MemorySize;
import io.quarkus.vertx.http.runtime.filters.Filters;
import io.quarkus.vertx.http.runtime.security.QuarkusHttpUser;
import io.vertx.core.Handler;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Bounds what an agent can make the server hold. The MCP library accepts any request the global
 * limits allow and keeps what a handshake sends, so the bounds are applied here, to the MCP
 * endpoint only and after authentication: the size of a request, how many an account makes, and,
 * with {@link McpSessions}, how many sessions and open requests it holds. It also logs the tool
 * calls the library turns away before {@link McpToolCalls} sees them.
 */
@ApplicationScoped
public class McpRequestGuard {
  private static final Logger LOG = Logger.getLogger(McpRequestGuard.class.getName());
  private static final String ENDPOINT = "/mcp";
  private static final String SESSION_HEADER = "Mcp-Session-Id";
  private static final long OPEN_RETRY_SECONDS = 5;
  // Behind Quarkus authorization (100), so only a request with a valid token gets this far.
  private static final int ADMIT = 50;
  private static final int INSPECT = 40;

  /**
   * A handshake or subscription is kept for as long as it lives; real ones are a few hundred bytes.
   */
  private static final int KEPT_BODY_BYTES = 16 * 1024;

  private static final Set<String> KEPT_METHODS = Set.of("initialize", "subscriptions/listen");

  @Inject McpRateLimiter limiter;
  @Inject McpSessions sessions;
  @Inject ConnectionManager connections;
  @Inject ToolManager tools;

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
    // Only the Streamable HTTP endpoint is served: the library's older SSE transport, below it,
    // holds
    // a connection per stream.
    String path = context.normalizedPath();
    if (!path.equals(ENDPOINT) && !path.equals(ENDPOINT + "/")) {
      refuse(context, 404);
      return;
    }
    if (!hold(context, caller.account())) {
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

  /** Takes one of the account's places for this request and watches for the session it opens. */
  private boolean hold(RoutingContext context, UUID account) {
    if (context.response().closed()) {
      return false;
    }
    if (!sessions.enter(account)) {
      tooMany(context, OPEN_RETRY_SECONDS);
      return false;
    }
    String presented = context.request().getHeader(SESSION_HEADER);
    if (presented != null) {
      sessions.used(account, presented);
    }
    // Without a live session the library creates a connection for the request.
    boolean connects =
        context.request().method() == HttpMethod.POST
            && (presented == null || !connections.has(presented));
    context.addHeadersEndHandler(
        done -> {
          String issued = context.response().headers().get(SESSION_HEADER);
          if (issued != null) {
            sessions.opened(account, issued);
          }
        });
    var finished = new AtomicBoolean();
    context.addEndHandler(
        done -> {
          // A response that is both ended and closed can report twice.
          if (finished.compareAndSet(false, true)) {
            sessions.leave(account);
            if (connects) {
              sessions.discardAbandoned();
            }
          }
        });
    return true;
  }

  private void inspect(RoutingContext context) {
    JsonObject message = guarded(context) ? message(context) : null;
    if (message == null) {
      context.next();
      return;
    }
    if (keptTooLarge(context, message)) {
      refuse(context, 413);
      return;
    }
    if (context.request().method() == HttpMethod.POST
        && "tools/call".equals(message.getValue("method"))
        && context.user() instanceof QuarkusHttpUser user) {
      logUnlessRun(context, McpCaller.of(user.getSecurityIdentity()), message);
      // The library fails on a call with no name and never answers it.
      if (message.getValue("params") instanceof JsonObject params
          && params.getValue("name") == null) {
        refuse(context, 400);
        return;
      }
    }
    context.next();
  }

  private static boolean keptTooLarge(RoutingContext context, JsonObject message) {
    return context.body().buffer().length() > KEPT_BODY_BYTES
        && KEPT_METHODS.contains(String.valueOf(message.getValue("method")));
  }

  /**
   * Logs a tool call that is answered without {@link McpToolCalls} having run it: an unknown tool,
   * or arguments the library cannot use. Nothing the agent sent is logged; a tool is named only
   * when it is one of ours.
   */
  private void logUnlessRun(RoutingContext context, McpCaller caller, JsonObject message) {
    var ran = new AtomicBoolean();
    context.put(McpToolCalls.RAN, ran);
    String tool = toolName(message);
    // When the answer starts, a tool that was going to run has started. The end handler cannot tell
    // an answered request from an abandoned one: over HTTP/2 it may report a closed connection.
    context.addHeadersEndHandler(
        done -> {
          if (!ran.get()) {
            LOG.info(McpToolCalls.line(tool, caller, "REJECTED"));
          }
        });
  }

  private String toolName(JsonObject message) {
    if (message.getValue("params") instanceof JsonObject params
        && params.getValue("name") instanceof String name) {
      var known = tools.getTool(name);
      if (known != null) {
        return known.name();
      }
    }
    return "unknown";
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
