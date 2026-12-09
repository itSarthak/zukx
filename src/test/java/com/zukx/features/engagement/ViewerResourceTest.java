package com.zukx.features.engagement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.features.engagement.service.AvatarTone;
import com.zukx.support.EngagementApi;
import com.zukx.support.OwnerApi;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

@QuarkusTest
class ViewerResourceTest {
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @TestHTTPResource URI base;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  @Test
  void returnsTheDisplayNameAndToneButNeverTheEmail() throws Exception {
    UUID reader = OwnerApi.author(database);
    try (var http = HttpClient.newHttpClient()) {
      var response =
          http.send(EngagementApi.get(base, key, reader, "/me/viewer"), BodyHandlers.ofString());
      assertEquals(200, response.statusCode());
      assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
      var body = json.readTree(response.body());
      assertEquals("Fixture", body.path("displayName").asText());
      assertEquals(AvatarTone.of(reader), body.path("avatarTone").asInt());
      assertFalse(response.body().contains("@example.test"));
      assertFalse(body.has("email"));
    }
  }

  @Test
  void prefersTheGoogleDisplayNameAndFallsBackToReader() throws Exception {
    UUID named = OwnerApi.author(database);
    UUID anonymous = OwnerApi.author(database);
    try (var connection = database.getConnection()) {
      try (var update =
          connection.prepareStatement("UPDATE authors SET display_name = ? WHERE id = ?")) {
        update.setString(1, "Ada Lovelace");
        update.setObject(2, named);
        update.executeUpdate();
      }
      try (var update =
          connection.prepareStatement(
              "UPDATE authors SET first_name = NULL, last_name = NULL WHERE id = ?")) {
        update.setObject(1, anonymous);
        update.executeUpdate();
      }
    }
    try (var http = HttpClient.newHttpClient()) {
      assertEquals(
          "Ada Lovelace",
          json.readTree(
                  http.send(
                          EngagementApi.get(base, key, named, "/me/viewer"),
                          BodyHandlers.ofString())
                      .body())
              .path("displayName")
              .asText());
      assertEquals(
          "Reader",
          json.readTree(
                  http.send(
                          EngagementApi.get(base, key, anonymous, "/me/viewer"),
                          BodyHandlers.ofString())
                      .body())
              .path("displayName")
              .asText());
    }
  }

  @Test
  void rejectsRequestsWithoutAServiceAssertion() throws Exception {
    try (var http = HttpClient.newHttpClient()) {
      var response =
          http.send(EngagementApi.unsigned(base, "GET", "/me/viewer"), BodyHandlers.discarding());
      assertEquals(401, response.statusCode());
    }
  }

  @Test
  void answers404ForAnAccountThatNoLongerExists() throws Exception {
    try (var http = HttpClient.newHttpClient()) {
      var response =
          http.send(
              EngagementApi.get(base, key, UUID.randomUUID(), "/me/viewer"),
              BodyHandlers.discarding());
      assertTrue(response.statusCode() == 404);
    }
  }
}
