package com.zukx.features.mcp;

import io.quarkus.vertx.http.runtime.filters.Filters;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import java.util.List;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * The MCP specification asks a server to validate {@code Origin}, so that a web page cannot drive
 * an agent endpoint from a visitor's browser. Agent clients send no {@code Origin} and are
 * unaffected; a request that names one is refused unless it is listed, which by default none is.
 * This runs before authentication and applies to the MCP endpoint only.
 */
@ApplicationScoped
public class McpOriginCheck {
  private static final String ENDPOINT = "/mcp";
  // Ahead of Quarkus authentication (200) and authorization (100).
  private static final int PRIORITY = 400;

  private final List<String> allowed;

  McpOriginCheck(
      @ConfigProperty(name = "zukx.mcp.allowed-origins") Optional<List<String>> allowed) {
    this.allowed = allowed.orElse(List.of());
  }

  void register(@Observes Filters filters) {
    filters.register(this::check, PRIORITY);
  }

  private void check(RoutingContext context) {
    String path = context.normalizedPath();
    boolean endpoint = path.equals(ENDPOINT) || path.startsWith(ENDPOINT + "/");
    if (endpoint && !allowed.containsAll(context.request().headers().getAll("Origin"))) {
      context.response().setStatusCode(403).end();
      return;
    }
    context.next();
  }
}
