package com.zukx.features.media;

import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

@ApplicationScoped
public class AssetService {
  private static final Logger LOG = Logger.getLogger(AssetService.class);

  @Inject AgroalDataSource database;
  @Inject MinioStorage minio;
  @Inject CloudinaryStorage cloud;

  @ConfigProperty(name = "zukx.storage.provider")
  String provider;

  Metadata upload(UUID author, Path path, String mime) throws IOException, SQLException {
    long size = ImageValidation.requireImage(path, mime);
    UUID id = UUID.randomUUID();
    String key = provider + "/" + id;
    try {
      switch (provider) {
        case "minio" -> minio.store(id.toString(), path, mime);
        case "cloudinary" -> cloud.store(id.toString(), path, mime);
        default -> throw new IllegalArgumentException();
      }
    } catch (Exception failure) {
      LOG.errorf(
          failure, "Asset upload failed for provider=%s key=%s mime=%s", provider, key, mime);
      throw new WebApplicationException(503);
    }
    try (var connection = database.getConnection();
        var insert =
            connection.prepareStatement(
                "INSERT INTO assets (id, owner_author_id, storage_key, mime_type, size_bytes) VALUES (?, ?, ?, ?, ?)")) {
      insert.setObject(1, id);
      insert.setObject(2, author);
      insert.setString(3, key);
      insert.setString(4, mime);
      insert.setLong(5, size);
      insert.executeUpdate();
    } catch (SQLException failure) {
      try {
        remove(key);
      } catch (Exception cleanupFailure) {
        failure.addSuppressed(cleanupFailure);
      }
      throw failure;
    }
    return new Metadata(id, mime, size, "/media/" + id);
  }

  Asset owned(UUID author, UUID id) throws SQLException {
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement(
                "SELECT storage_key, mime_type, size_bytes FROM assets WHERE owner_author_id = ? AND id = ?")) {
      query.setObject(1, author);
      query.setObject(2, id);
      try (var row = query.executeQuery()) {
        if (!row.next()) {
          throw new WebApplicationException(404);
        }
        return new Asset(row.getString(1), row.getString(2), row.getLong(3));
      }
    }
  }

  Response response(Asset asset) {
    InputStream input;
    try {
      String id = id(asset.key());
      input = asset.key().startsWith("minio/") ? minio.open(id) : cloud.open(id, asset.mime());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new WebApplicationException(503);
    } catch (Exception failure) {
      LOG.errorf(failure, "Asset read failed for key=%s", asset.key());
      throw new WebApplicationException(503);
    }
    StreamingOutput bytes =
        output -> {
          try (input) {
            input.transferTo(output);
          }
        };
    return Response.ok(bytes, asset.mime())
        .header("Cache-Control", "no-store")
        .header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; sandbox")
        .header("X-Content-Type-Options", "nosniff")
        .header("Cross-Origin-Resource-Policy", "same-origin")
        .build();
  }

  void remove(String key) throws IOException {
    String id = id(key);
    if (key.startsWith("minio/")) {
      minio.remove(id);
    } else {
      cloud.remove(id);
    }
  }

  private static String id(String key) {
    if (!key.matches("(?:minio|cloudinary)/[0-9a-f-]{36}")) {
      throw new IllegalArgumentException();
    }
    return key.substring(key.indexOf('/') + 1);
  }

  public record Metadata(UUID id, String mimeType, long size, String path) {}

  record Asset(String key, String mime, long size) {}
}
