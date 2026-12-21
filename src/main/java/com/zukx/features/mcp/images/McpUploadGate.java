package com.zukx.features.mcp.images;

import com.zukx.features.media.ImageUploads;
import io.quarkus.vertx.http.runtime.filters.Filters;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Refuses a request to an upload link before its body is read. Nobody has signed in here, so
 * without a live link the server takes in nothing: no temporary file, no parsing. {@link
 * McpUploadResource} checks the link again when it spends it.
 */
@ApplicationScoped
public class McpUploadGate {
  private static final int PRIORITY = 400;
  // Room for the multipart envelope around an image of the largest size.
  private static final long MAX_BODY = ImageUploads.MAX_BYTES + 64 * 1024;

  @Inject UploadLinks links;

  @ConfigProperty(name = "zukx.mcp.allowed-origins")
  Optional<List<String>> allowedOrigins;

  void register(@Observes Filters filters) {
    filters.register(this::check, PRIORITY);
  }

  private void check(RoutingContext context) {
    String path = context.normalizedPath();
    if (!path.startsWith(McpUploadResource.PATH)) {
      context.next();
      return;
    }
    // Agents send no Origin. As on /mcp, a web page may not use this from a visitor's browser.
    if (!allowedOrigins
        .orElse(List.of())
        .containsAll(context.request().headers().getAll("Origin"))) {
      refuse(context, 403);
    } else if (!links.isOpen(path.substring(McpUploadResource.PATH.length()))) {
      refuse(context, 404);
    } else if (declaredLength(context) > MAX_BODY) {
      refuse(context, 413);
    } else {
      context.next();
    }
  }

  private static long declaredLength(RoutingContext context) {
    String length = context.request().getHeader("Content-Length");
    if (length == null) {
      return 0;
    }
    try {
      return Long.parseLong(length);
    } catch (NumberFormatException malformed) {
      return Long.MAX_VALUE;
    }
  }

  private static void refuse(RoutingContext context, int status) {
    context.response().setStatusCode(status).putHeader("Cache-Control", "no-store").end();
  }
}
