package com.zukx.features.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zukx.support.OwnerApi;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.Base64;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

@QuarkusTest
class UploadLimitsIT {
  private static final byte[] PNG =
      Base64.getDecoder()
          .decode(
              "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZkAAAAASUVORK5CYII=");
  @TestHTTPResource URI base;
  @Inject AgroalDataSource database;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  @Test
  void anAccountCanUploadTwentyImagesAMinuteAndGetsA429AfterThat() throws Exception {
    UUID owner = OwnerApi.author(database);
    try (var http = HttpClient.newHttpClient()) {
      for (int i = 0; i < 20; i++) {
        assertEquals(
            201, http.send(upload(owner), BodyHandlers.discarding()).statusCode(), "upload " + i);
      }
      var limited = http.send(upload(owner), BodyHandlers.discarding());
      assertEquals(429, limited.statusCode());
      assertTrue(limited.headers().firstValue("Retry-After").isPresent());
      // Another account is unaffected.
      assertEquals(
          201,
          http.send(upload(OwnerApi.author(database)), BodyHandlers.discarding()).statusCode());
    }
  }

  @Test
  void anAccountAtItsFileCountIsToldToRemoveUnusedImages() throws Exception {
    UUID owner = OwnerApi.author(database);
    insertAssets(owner, 300, 1);
    try (var http = HttpClient.newHttpClient()) {
      var refused = http.send(upload(owner), BodyHandlers.ofString());
      assertEquals(422, refused.statusCode());
      assertTrue(refused.body().contains("Storage limit reached"));
    }
  }

  @Test
  void anAccountAtItsByteAllowanceIsRefused() throws Exception {
    UUID owner = OwnerApi.author(database);
    insertAssets(owner, 1, 524_288_000L);
    try (var http = HttpClient.newHttpClient()) {
      assertEquals(422, http.send(upload(owner), BodyHandlers.discarding()).statusCode());
    }
  }

  @Test
  void aRefusedUploadStoresNothing() throws Exception {
    UUID owner = OwnerApi.author(database);
    insertAssets(owner, 300, 1);
    try (var http = HttpClient.newHttpClient()) {
      http.send(upload(owner), BodyHandlers.discarding());
    }
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement("SELECT count(*) FROM assets WHERE owner_author_id = ?")) {
      query.setObject(1, owner);
      try (var rows = query.executeQuery()) {
        rows.next();
        assertEquals(300, rows.getLong(1));
      }
    }
  }

  private void insertAssets(UUID owner, int count, long bytes) throws SQLException {
    try (var connection = database.getConnection();
        var insert =
            connection.prepareStatement(
                "INSERT INTO assets (id, owner_author_id, storage_key, mime_type, size_bytes)"
                    + " SELECT gen_random_uuid(), ?, 'minio/' || gen_random_uuid(), 'image/png', ?"
                    + " FROM generate_series(1, ?)")) {
      insert.setObject(1, owner);
      insert.setLong(2, bytes);
      insert.setInt(3, count);
      insert.executeUpdate();
    }
  }

  private java.net.http.HttpRequest upload(UUID owner) throws Exception {
    String boundary = "zukx-fixture";
    var body = new ByteArrayOutputStream();
    body.write(
        ("--"
                + boundary
                + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"test\"\r\n"
                + "Content-Type: image/png\r\n\r\n")
            .getBytes(StandardCharsets.US_ASCII));
    body.write(PNG);
    body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII));
    return OwnerApi.request(base, key, owner, "/assets")
        .header("Content-Type", "multipart/form-data; boundary=" + boundary)
        .POST(BodyPublishers.ofByteArray(body.toByteArray()))
        .build();
  }
}
