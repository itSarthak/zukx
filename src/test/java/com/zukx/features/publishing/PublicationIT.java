package com.zukx.features.publishing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.support.EngagementApi;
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
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

@QuarkusTest
class PublicationIT {
  @TestHTTPResource URI base;
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  @Test
  void publishesOnlyReaderContentAndMovesTheLiveSlugWithoutPromotingDraftEdits() throws Exception {
    UUID author = OwnerApi.author(database);
    UUID id = UUID.randomUUID();
    String post = "/posts/" + id;
    try (var http = HttpClient.newHttpClient()) {
      assertEquals(
          200,
          request(http, author, "/posts", "POST", null, "{\"id\":\"" + id + "\"}").statusCode());
      var blank = json.readTree(request(http, author, post, "GET", null, null).body());
      assertTrue(blank.path("publication").isNull());
      assertTrue(blank.path("pendingReaderChanges").isBoolean());
      assertFalse(blank.path("pendingReaderChanges").asBoolean());
      var rejected =
          request(http, author, post + "/publication", "PUT", 1L, "{\"slug\":\"first-name\"}");
      assertEquals(422, rejected.statusCode());
      assertTrue(json.readTree(rejected.body()).path("fieldErrors").has("title"));
      var saved =
          request(http, author, post + "/draft", "PUT", 1L, document("Live title", "Author note"));
      assertEquals(200, saved.statusCode());
      UUID guest = UUID.randomUUID();
      assertEquals(
          404,
          http.send(
                  EngagementApi.visit(base, key, null, guest, "POST", post + "/view", null),
                  BodyHandlers.ofString())
              .statusCode());
      var published =
          request(http, author, post + "/publication", "PUT", 2L, "{\"slug\":\"first-name\"}");
      assertEquals(200, published.statusCode());
      assertEquals(
          200,
          http.send(
                  EngagementApi.visit(base, key, null, guest, "POST", post + "/view", null),
                  BodyHandlers.ofString())
              .statusCode());
      try (var connection = database.getConnection();
          var query =
              connection.prepareStatement(
                  "SELECT read_seconds FROM publications WHERE post_id = ?")) {
        query.setObject(1, id);
        try (var row = query.executeQuery()) {
          assertTrue(row.next());
          assertEquals(1, row.getObject(1, Integer.class));
        }
      }
      var snapshot = json.readTree(published.body());
      assertEquals("Live title", snapshot.path("title").asText());
      assertEquals("Authored description", snapshot.path("description").asText());
      assertEquals("Reader-facing text", snapshot.path("summary").asText());
      assertEquals(1, snapshot.path("blocks").size());
      assertEquals("Classics", snapshot.path("tags").get(1).path("label").asText());
      assertFalse(snapshot.path("pendingReaderChanges").asBoolean());
      assertTrue(snapshot.path("canonicalUrl").asText().endsWith("/first-name"));
      String date = snapshot.path("firstPublishedAt").asText();
      assertFalse(date.isBlank());

      assertEquals(
          200,
          request(
                  http,
                  author,
                  post + "/draft",
                  "PUT",
                  3L,
                  document("Live title", "New private note"))
              .statusCode());
      var live =
          json.readTree(request(http, author, post + "/publication", "GET", null, null).body());
      assertFalse(live.path("pendingReaderChanges").asBoolean());
      var privateEdit = json.readTree(request(http, author, post, "GET", null, null).body());
      assertFalse(privateEdit.path("pendingReaderChanges").asBoolean());
      assertEquals(
          200,
          request(
                  http,
                  author,
                  post + "/draft",
                  "PUT",
                  4L,
                  document("New working title", "New private note"))
              .statusCode());
      var detail = request(http, author, post, "GET", null, null);
      assertEquals("\"revision-5\"", detail.headers().firstValue("etag").orElseThrow());
      var working = json.readTree(detail.body());
      assertEquals("New working title", working.path("title").asText());
      assertEquals("Live title", working.path("publication").path("title").asText());
      assertEquals(date, working.path("publication").path("firstPublishedAt").asText());
      assertTrue(working.path("pendingReaderChanges").asBoolean());
      var moved =
          json.readTree(
              request(http, author, post + "/slug", "PATCH", 5L, "{\"slug\":\"moved-name\"}")
                  .body());
      assertEquals("moved-name", moved.path("slug").asText());
      assertEquals("Live title", moved.path("title").asText());
      assertTrue(moved.path("pendingReaderChanges").asBoolean());

      var promoted =
          json.readTree(request(http, author, post + "/publication", "PUT", 6L, "{}").body());
      assertEquals("New working title", promoted.path("title").asText());
      assertEquals("moved-name", promoted.path("slug").asText());
      assertEquals(date, promoted.path("firstPublishedAt").asText());
    }
  }

  @Test
  void copiesTheWorkingDraftAndAppliesRevisionGuardedLifecycleTransitions() throws Exception {
    UUID author = OwnerApi.author(database);
    UUID id = UUID.randomUUID();
    UUID copyId = UUID.randomUUID();
    String post = "/posts/" + id;
    String publication = post + "/publication";
    try (var http = HttpClient.newHttpClient()) {
      assertEquals(
          200,
          request(http, author, "/posts", "POST", null, "{\"id\":\"" + id + "\"}").statusCode());
      assertEquals(
          200,
          request(http, author, post + "/draft", "PUT", 1L, document("Source", "Original note"))
              .statusCode());
      assertEquals(
          200, request(http, author, publication, "PUT", 2L, "{\"slug\":\"source\"}").statusCode());
      assertEquals(
          200,
          request(http, author, post + "/draft", "PUT", 3L, document("Working", "New note"))
              .statusCode());

      String copyBody = "{\"id\":\"" + copyId + "\",\"copyFrom\":\"" + id + "\"}";
      assertEquals(412, request(http, author, "/posts", "POST", 3L, copyBody).statusCode());
      var copy = request(http, author, "/posts", "POST", 4L, copyBody);
      assertEquals(200, copy.statusCode());
      var copied = json.readTree(copy.body());
      assertEquals(copyId.toString(), copied.path("id").asText());
      assertEquals("draft", copied.path("status").asText());
      assertEquals("Working", copied.path("title").asText());
      assertEquals("New note", copied.path("blocks").get(1).path("text").asText());
      assertTrue(copied.path("slug").isNull());

      assertEquals(412, request(http, author, publication, "DELETE", 3L, null).statusCode());
      var unpublished = request(http, author, publication, "DELETE", 4L, null);
      assertEquals(200, unpublished.statusCode());
      assertEquals("draft", json.readTree(unpublished.body()).path("status").asText());
      assertEquals(404, request(http, author, publication, "GET", null, null).statusCode());
      var archived = request(http, author, post + "/archive", "POST", 5L, null);
      assertEquals(200, archived.statusCode());
      assertEquals("archived", json.readTree(archived.body()).path("status").asText());
      assertEquals(
          409,
          request(http, author, post + "/draft", "PUT", 6L, document("Locked", "Note"))
              .statusCode());
      assertEquals(200, request(http, author, post + "/restore", "POST", 6L, null).statusCode());
      assertEquals(204, request(http, author, post, "DELETE", 7L, null).statusCode());
      assertEquals(404, request(http, author, post, "GET", null, null).statusCode());
      assertEquals(
          copied, json.readTree(request(http, author, "/posts", "POST", 4L, copyBody).body()));
    }
  }

  static String document(String title, String note) {
    return """
        {"title":"%s","description":"Authored description","contentFormatVersion":1,
          "tagLabels":["Books","Classics"],
          "blocks":[{"id":"body","type":"text","text":"Reader-facing text"},
                    {"id":"private","type":"private-note","text":"%s"},
                    {"id":"later","type":"tk-reminder","text":"Remember this"},
                    {"id":"empty","type":"text","text":"  "}]}
        """
        .formatted(title, note);
  }

  private HttpResponse<String> request(
      HttpClient http, UUID author, String path, String method, Long revision, String body)
      throws Exception {
    var request =
        OwnerApi.request(base, key, author, path).header("Content-Type", "application/json");
    if (revision != null) {
      request.header("If-Match", "\"revision-" + revision + "\"");
    }
    return http.send(
        request
            .method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body))
            .build(),
        BodyHandlers.ofString());
  }
}
