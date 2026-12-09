package com.zukx.features.media;

import com.zukx.shared.http.ApiErrorMapper.ValidationException;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Keeps one account from using up shared storage and CPU. The count and byte totals come from the
 * existing {@code assets} table; the decode gate is in memory. Nothing new is stored.
 */
@ApplicationScoped
public class UploadQuota {
  @Inject AgroalDataSource database;

  @ConfigProperty(name = "zukx.upload.max-assets", defaultValue = "300")
  long maxAssets;

  @ConfigProperty(name = "zukx.upload.max-bytes", defaultValue = "524288000")
  long maxBytes;

  private final Semaphore decodes;

  public UploadQuota(
      @ConfigProperty(name = "zukx.upload.concurrent-decodes", defaultValue = "4") int concurrent) {
    this.decodes = new Semaphore(Math.max(1, concurrent));
  }

  /** Throws a 422 when this upload would take the account past its file or byte allowance. */
  public void require(UUID account, long incomingBytes) throws SQLException {
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement(
                "SELECT count(*), coalesce(sum(size_bytes), 0) FROM assets WHERE owner_author_id = ?")) {
      query.setObject(1, account);
      try (var row = query.executeQuery()) {
        row.next();
        if (row.getLong(1) >= maxAssets || row.getLong(2) + Math.max(0, incomingBytes) > maxBytes) {
          throw new ValidationException(
              Map.of("file", "Storage limit reached. Remove unused images to upload more."));
        }
      }
    }
  }

  /** Holds one of a few decode slots; a request that cannot get one soon is told to retry. */
  public Slot acquire() {
    try {
      if (!decodes.tryAcquire(3, TimeUnit.SECONDS)) {
        throw new WebApplicationException(503);
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new WebApplicationException(503);
    }
    return decodes::release;
  }

  /** Released by try-with-resources. */
  public interface Slot extends AutoCloseable {
    @Override
    void close();
  }
}
