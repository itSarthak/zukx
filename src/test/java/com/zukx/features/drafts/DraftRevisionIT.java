package com.zukx.features.drafts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.support.OwnerApi;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.List;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

@QuarkusTest
class DraftRevisionIT {
  @TestHTTPResource URI base;
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  @Test
  void appliesABatchOnceAndRequiresTheAcknowledgedRevisionForReplacement() throws Exception {
    UUID author = OwnerApi.author(database);
    UUID post = UUID.randomUUID();
    try (var http = HttpClient.newHttpClient()) {
      var created = send(http, author, "/posts", "POST", null, "{\"id\":\"" + post + "\"}");
      String block = json.readTree(created.body()).path("blocks").get(0).path("id").asText();
      String secretText = "private-text-marker";
      String batch =
          """
          {"contentFormatVersion":1,"metadata":{"title":"Working title"},"operations":[
             {"op":"update","id":"%s","changes":{"text":"%s"}}
          ]}
          """
              .formatted(block, secretText);
      String path = "/posts/" + post + "/draft";
      assertEquals(428, send(http, author, path, "PATCH", null, batch).statusCode());
      var saved = send(http, author, path, "PATCH", 1L, batch);
      assertEquals(200, saved.statusCode());
      assertEquals("\"revision-2\"", saved.headers().firstValue("etag").orElseThrow());
      assertEquals(
          secretText, json.readTree(saved.body()).path("blocks").get(0).path("text").asText());
      var stale = send(http, author, path, "PATCH", 1L, batch);
      assertEquals(412, stale.statusCode());
      assertFalse(stale.body().contains(secretText));
      var invalid =
          send(
              http,
              author,
              path,
              "PATCH",
              2L,
              "{\"contentFormatVersion\":1,\"operations\":[{\"op\":\"move\",\"id\":\""
                  + block
                  + "\",\"afterId\":\""
                  + block
                  + "\"}]}");
      assertEquals(422, invalid.statusCode());
      var tooMany =
          send(
              http,
              author,
              path,
              "PATCH",
              2L,
              "{\"contentFormatVersion\":1,\"operations\":["
                  + String.join(",", java.util.Collections.nCopies(513, "{}"))
                  + "]}");
      assertEquals(422, tooMany.statusCode());
      var replace =
          send(
              http,
              author,
              path,
              "PUT",
              2L,
              "{\"contentFormatVersion\":1,\"title\":\"Chosen version\",\"blocks\":[]}");
      assertEquals(200, replace.statusCode());
      assertEquals("Chosen version", json.readTree(replace.body()).path("title").asText());
      assertEquals("\"revision-3\"", replace.headers().firstValue("etag").orElseThrow());
    }
  }

  @Test
  void excludesForeignAssetsAndRejectsWritesOnceArchivedOrDeleted() throws Exception {
    UUID author = OwnerApi.author(database);
    UUID other = OwnerApi.author(database);
    UUID asset = UUID.randomUUID();
    UUID foreign = UUID.randomUUID();
    try (var connection = database.getConnection();
        var insert =
            connection.prepareStatement(
                "INSERT INTO assets VALUES (?, ?, ?, 'image/png', 50, now())")) {
      for (var pair : List.of(List.of(asset, author), List.of(foreign, other))) {
        insert.setObject(1, pair.get(0));
        insert.setObject(2, pair.get(1));
        insert.setString(3, "fixtures/" + pair.get(0));
        insert.executeUpdate();
      }
    }
    UUID post = UUID.randomUUID();
    String path = "/posts/" + post + "/draft";
    try (var http = HttpClient.newHttpClient()) {
      assertEquals(
          200,
          send(http, author, "/posts", "POST", null, "{\"id\":\"" + post + "\"}").statusCode());
      String document =
          """
          {"contentFormatVersion":1,"title":"","blocks":[
             {"id":"image","type":"image","assetId":"%s","alt":"Fixture","decorative":false}
          ]}
          """;
      assertEquals(
          422, send(http, author, path, "PUT", 1L, document.formatted(foreign)).statusCode());
      assertEquals(
          200, send(http, author, path, "PUT", 1L, document.formatted(asset)).statusCode());
      try (var connection = database.getConnection();
          var query =
              connection.prepareStatement("SELECT asset_id FROM draft_assets WHERE post_id = ?")) {
        query.setObject(1, post);
        try (var rows = query.executeQuery()) {
          rows.next();
          assertEquals(asset, rows.getObject(1, UUID.class));
        }
        try (var update =
            connection.prepareStatement(
                "UPDATE posts SET lifecycle_state_code = 2, revision = 3 WHERE id = ?")) {
          update.setObject(1, post);
          update.executeUpdate();
        }
      }
      assertEquals(
          409, send(http, author, path, "PUT", 3L, document.formatted(asset)).statusCode());
      assertEquals(404, send(http, other, path, "PUT", 3L, document.formatted(asset)).statusCode());
    }
  }

  private HttpResponse<String> send(
      HttpClient http, UUID author, String path, String method, Long revision, String payload)
      throws Exception {
    var request =
        OwnerApi.request(base, key, author, path).header("Content-Type", "application/json");
    if (revision != null) {
      request.header("If-Match", "\"revision-" + revision + "\"");
    }
    return http.send(
        request.method(method, BodyPublishers.ofString(payload)).build(), BodyHandlers.ofString());
  }
}
