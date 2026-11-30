package com.zukx.features.profile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.support.OwnerApi;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

@QuarkusTest
class PrivacyIT {
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @TestHTTPResource URI base;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  @Test
  void retainsProfileForTheOwnerAndHidesItFromPublicRequests() throws Exception {
    UUID author = OwnerApi.author(database);
    String handle = "author-" + author.toString().substring(0, 18);
    try (var http = HttpClient.newHttpClient()) {
      var profile =
          http.send(
              patch(author, "/profile", "{\"bio\":\"A field note\"}"), BodyHandlers.ofString());
      assertEquals(200, profile.statusCode());
      assertEquals("A field note", json.readTree(profile.body()).path("bio").asText());
      UUID other = OwnerApi.author(database);
      UUID foreignImage = UUID.randomUUID();
      try (var connection = database.getConnection();
          var insert =
              connection.prepareStatement(
                  "INSERT INTO assets (id, owner_author_id, storage_key, mime_type, size_bytes) VALUES (?, ?, ?, 'image/png', 1)")) {
        insert.setObject(1, foreignImage);
        insert.setObject(2, other);
        insert.setString(3, "minio/" + foreignImage);
        insert.executeUpdate();
      }
      assertEquals(
          422,
          http.send(
                  patch(
                      author,
                      "/profile",
                      "{\"profileImageAssetId\":\""
                          + foreignImage
                          + "\",\"bio\":\"Rejected update\"}"),
                  BodyHandlers.discarding())
              .statusCode());

      var visibility =
          http.send(
              patch(author, "/visibility", "{\"visibility\":\"private\"}"),
              BodyHandlers.ofString());
      assertEquals(200, visibility.statusCode());
      var publicWall =
          HttpRequest.newBuilder(base.resolve("/api/v1/reader/authors/" + handle)).build();
      var hidden = json.readTree(http.send(publicWall, BodyHandlers.ofString()).body());
      assertEquals("private", hidden.path("state").asText());
      assertFalse(hidden.has("profile"));

      var request = OwnerApi.request(base, key, author, "/wall-preview").build();
      var preview = http.send(request, BodyHandlers.ofString());
      assertEquals("no-store", preview.headers().firstValue("Cache-Control").orElseThrow());
      assertEquals(
          "A field note", json.readTree(preview.body()).path("profile").path("bio").asText());
      var unauthorized = HttpRequest.newBuilder(base.resolve("/api/v1/me/wall-preview")).build();
      assertEquals(401, http.send(unauthorized, BodyHandlers.discarding()).statusCode());
      var otherPreview =
          http.send(
              OwnerApi.request(base, key, other, "/wall-preview?handle=" + handle).build(),
              BodyHandlers.ofString());
      assertFalse(otherPreview.body().contains("A field note"));

      assertEquals(
          200,
          http.send(
                  patch(author, "/visibility", "{\"visibility\":\"public\"}"),
                  BodyHandlers.discarding())
              .statusCode());
      var restored = json.readTree(http.send(publicWall, BodyHandlers.ofString()).body());
      assertEquals("A field note", restored.path("profile").path("bio").asText());
    }
  }

  @Test
  void logsSettingsFailuresWithoutSubmittedValues() throws Exception {
    var messages = new StringBuilder();
    var logger = Logger.getLogger("com.zukx.shared.http");
    var handler =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            messages.append(record.getMessage()).append(record.getThrown());
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    logger.addHandler(handler);
    try (var http = HttpClient.newHttpClient()) {
      var response =
          http.send(
              patch(
                  OwnerApi.author(database),
                  "/visibility",
                  "{\"visibility\":\"submitted-private-value\"}"),
              BodyHandlers.ofString());
      assertEquals(422, response.statusCode());
      String correlation = response.headers().firstValue("x-correlation-id").orElseThrow();
      assertTrue(
          messages
              .toString()
              .contains(
                  "operation=owner_profile code=VALIDATION_FAILED correlationId=" + correlation));
      assertFalse(messages.toString().contains("submitted-private-value"));
      assertFalse(response.body().contains("submitted-private-value"));
    } finally {
      logger.removeHandler(handler);
    }
  }

  private HttpRequest patch(UUID author, String path, String body) throws Exception {
    return OwnerApi.request(base, key, author, path)
        .header("Content-Type", "application/json")
        .method("PATCH", BodyPublishers.ofString(body))
        .build();
  }
}
