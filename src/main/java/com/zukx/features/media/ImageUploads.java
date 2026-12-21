package com.zukx.features.media;

import com.zukx.features.engagement.service.EngagementRateLimiter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.UUID;

/**
 * How an image gets into an account, whoever sends it: the upload rate limit, the account's storage
 * quota, a decode slot, content validation and storage, in that order.
 */
@ApplicationScoped
public class ImageUploads {
  public static final long MAX_BYTES = ImageValidation.MAX_BYTES;

  @Inject AssetService assets;
  @Inject UploadQuota quota;
  @Inject EngagementRateLimiter limiter;

  /** Takes a file that has already been received. */
  public AssetService.Metadata upload(UUID account, Path file, long size, String mime)
      throws IOException, SQLException {
    limiter.check(account, EngagementRateLimiter.Kind.UPLOAD);
    quota.require(account, size);
    try (var slot = quota.acquire()) {
      return assets.upload(account, file, mime);
    }
  }

  /**
   * For a file that still has to be fetched: {@link #admit} first, so a refused account costs
   * nothing, then {@link #slot()} held while fetching, then {@link #store}.
   */
  public void admit(UUID account) throws SQLException {
    limiter.check(account, EngagementRateLimiter.Kind.UPLOAD);
    quota.require(account, 1);
  }

  public UploadQuota.Slot slot() {
    return quota.acquire();
  }

  public AssetService.Metadata store(UUID account, Path file, String mime)
      throws IOException, SQLException {
    quota.require(account, Files.size(file));
    return assets.upload(account, file, mime);
  }

  /**
   * The type a file's first bytes claim, or null. The claim is then verified like any other upload,
   * so anything that only looks like an image is still refused.
   */
  public static String detect(Path file) throws IOException {
    byte[] head;
    try (InputStream input = Files.newInputStream(file)) {
      head = input.readNBytes(512);
    }
    String start = new String(head, StandardCharsets.ISO_8859_1);
    if (start.startsWith("\u0089PNG\r\n\u001a\n")) {
      return "image/png";
    }
    if (start.startsWith("\u00ff\u00d8\u00ff")) {
      return "image/jpeg";
    }
    if (start.startsWith("GIF87a") || start.startsWith("GIF89a")) {
      return "image/gif";
    }
    // Markup: an SVG, with or without a UTF-8 byte order mark. Validation reads the whole file.
    String text = start.startsWith("\u00ef\u00bb\u00bf") ? start.substring(3) : start;
    return text.stripLeading().startsWith("<") ? "image/svg+xml" : null;
  }
}
