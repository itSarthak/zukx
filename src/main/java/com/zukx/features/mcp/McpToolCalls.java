package com.zukx.features.mcp;

import com.zukx.features.engagement.api.EngagementErrors.RateLimitedException;
import com.zukx.features.mcp.auth.McpCaller;
import com.zukx.features.mcp.auth.Scope;
import com.zukx.features.onboarding.OnboardingService;
import com.zukx.shared.http.ApiErrorMapper;
import io.quarkiverse.mcp.server.ToolCallException;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * The one way an MCP tool runs: as the token's author, only with the scope it needs, within the
 * account's limits, logged once, and failing with a message the agent can act on.
 */
@ApplicationScoped
public class McpToolCalls {
  private static final Logger LOG = Logger.getLogger(McpToolCalls.class.getName());
  static final String STALE_REVISION =
      "The post changed; call get_post again and retry with the new revision";

  /** Set on a tool call's request; see {@link McpRequestGuard}. */
  static final String RAN = "zukx.mcp.toolRan";

  @Inject SecurityIdentity identity;
  @Inject McpRateLimiter limiter;
  @Inject OnboardingService onboarding;
  @Inject CurrentVertxRequest request;

  @FunctionalInterface
  public interface Action<T> {
    T run(McpCaller caller) throws Exception;
  }

  public <T> T run(String tool, Scope scope, McpRateLimiter.Kind limit, Action<T> action) {
    McpCaller caller = McpCaller.of(identity);
    markRun();
    String outcome = "INTERNAL_ERROR";
    try {
      if (!caller.scopes().contains(scope)) {
        throw new McpToolFailure(
            "MISSING_SCOPE",
            "This token does not have "
                + scope.value()
                + ". Create a token with that permission in ZUKX Settings.");
      }
      limiter.check(caller.account(), limit);
      T result = action.run(caller);
      outcome = "ok";
      return result;
    } catch (Exception | StackOverflowError | AssertionError | LinkageError failure) {
      // An Error that leaves the server sound, such as runaway recursion, fails only this call. The
      // rest, running out of memory above all, propagate.
      McpToolFailure refusal = refusal(failure);
      outcome = refusal.code();
      if (outcome.equals("INTERNAL_ERROR")) {
        // The type only: an exception message can quote stored content.
        LOG.warning(
            "operation=mcp_tool tool=" + tool + " exception=" + failure.getClass().getName());
      }
      throw new ToolCallException(refusal.getMessage());
    } finally {
      LOG.info(line(tool, caller, outcome));
    }
  }

  private void markRun() {
    var context = request.getCurrent();
    if (context != null && context.get(RAN) instanceof AtomicBoolean ran) {
      ran.set(true);
    }
  }

  /** The one log line a tool call leaves. */
  static String line(String tool, McpCaller caller, String outcome) {
    return "operation=mcp_tool tool="
        + tool
        + " tokenId="
        + caller.tokenId()
        + " accountId="
        + caller.account()
        + " outcome="
        + outcome;
  }

  /** Writing tools and reads of posts need a finished account; {@code get_profile} does not. */
  public void requireSetup(UUID account) throws SQLException {
    var profile = onboarding.profile(account);
    if (profile.handle() == null || !profile.sampleCompleted()) {
      throw new McpToolFailure("NOT_ONBOARDED", "Finish setup in the ZUKX app first");
    }
  }

  private static McpToolFailure refusal(Throwable failure) {
    if (failure instanceof McpToolFailure refusal) {
      return refusal;
    }
    if (failure instanceof RateLimitedException limited) {
      return new McpToolFailure(
          "RATE_LIMITED",
          "Too many requests for this account. Try again in "
              + limited.retryAfterSeconds()
              + " seconds.");
    }
    if (failure instanceof ApiErrorMapper.ValidationException invalid) {
      return new McpToolFailure(
          "VALIDATION_FAILED",
          invalid.fields().entrySet().stream()
              .map(field -> field.getKey() + ": " + field.getValue())
              .sorted()
              .collect(Collectors.joining(" ")));
    }
    int status =
        failure instanceof WebApplicationException web ? web.getResponse().getStatus() : 500;
    return switch (status) {
      case 404 -> new McpToolFailure("NOT_FOUND", "Post not found");
      case 409 ->
          new McpToolFailure(
              "CONFLICT",
              "The post's current state does not allow this. Call get_post again and check it.");
      case 412 -> new McpToolFailure("STALE_REVISION", STALE_REVISION);
      case 422 ->
          new McpToolFailure(
              "VALIDATION_FAILED", "ZUKX rejected these values. Check them and try again.");
      default ->
          new McpToolFailure(
              "INTERNAL_ERROR", "ZUKX could not complete the request. Try again in a moment.");
    };
  }
}
