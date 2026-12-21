package com.zukx.features.mcp.images;

import com.zukx.features.mcp.McpToolFailure;
import com.zukx.features.media.AssetService;
import com.zukx.features.media.ImageUploads;
import com.zukx.shared.http.ApiErrorMapper.ValidationException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Adds an image from an address to an account: downloaded by {@link RemoteImageFetcher}, then held
 * to the same rate limit, quota and content rules as an upload.
 */
@ApplicationScoped
public class RemoteImages {
  // A download holds a shared decode slot, so one account may not take them all with slow servers.
  private static final int AT_ONCE = 2;

  @Inject ImageUploads uploads;
  @Inject RemoteImageFetcher fetcher;

  private final Map<UUID, Integer> downloading = new ConcurrentHashMap<>();

  public AssetService.Metadata add(UUID account, String url) throws IOException, SQLException {
    uploads.admit(account);
    if (downloading.merge(account, 1, Integer::sum) > AT_ONCE) {
      finished(account);
      throw new McpToolFailure(
          "RATE_LIMITED", "Other images are still downloading. Wait for them and try again.");
    }
    try (var slot = uploads.slot()) {
      Path file = Files.createTempFile("zukx-image-", null);
      try {
        fetcher.fetch(url, file);
        return store(account, file);
      } finally {
        Files.deleteIfExists(file);
      }
    } finally {
      finished(account);
    }
  }

  private void finished(UUID account) {
    downloading.computeIfPresent(account, (id, count) -> count == 1 ? null : count - 1);
  }

  private AssetService.Metadata store(UUID account, Path file) throws IOException, SQLException {
    String mime = ImageUploads.detect(file);
    if (mime == null) {
      throw notAnImage();
    }
    try {
      return uploads.store(account, file, mime);
    } catch (ValidationException quota) {
      throw quota;
    } catch (WebApplicationException refused) {
      if (refused.getResponse().getStatus() != 422) {
        throw refused;
      }
      throw notAnImage();
    }
  }

  private static McpToolFailure notAnImage() {
    return new McpToolFailure(
        "VALIDATION_FAILED", "url: that is not a PNG, JPEG, GIF or safe SVG image.");
  }
}
