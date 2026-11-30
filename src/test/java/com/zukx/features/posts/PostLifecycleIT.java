package com.zukx.features.posts;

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
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

@QuarkusTest
class PostLifecycleIT {
  @TestHTTPResource URI base;
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  @Test
  void removesPublicAccessAndFeaturesOnUnpublishAndArchiveAndPreservesSlugAndDateOnRepublish()
      throws Exception {
    UUID author = OwnerApi.author(database);
    String handle = handleFor(author);
    UUID postId = UUID.randomUUID();
    String post = "/posts/" + postId;
    try (var http = HttpClient.newHttpClient()) {
      assertEquals(
          200,
          send(http, author, "/posts", "POST", null, "{\"id\":\"" + postId + "\"}").statusCode());
      assertEquals(
          200,
          send(http, author, post + "/draft", "PUT", 1L, document("Lifecycle title")).statusCode());
      var firstPub =
          send(http, author, post + "/publication", "PUT", 2L, "{\"slug\":\"lifecycle-slug\"}");
      assertEquals(200, firstPub.statusCode());
      String originalDate = json.readTree(firstPub.body()).path("firstPublishedAt").asText();
      assertEquals(
          200,
          send(http, author, post + "/featured-position", "PUT", 3L, "{\"position\":1}")
              .statusCode());

      // Stale revision rolls back and leaves publication and featured position intact
      assertEquals(412, send(http, author, post + "/publication", "DELETE", 3L, null).statusCode());
      var wallLive =
          json.readTree(
              http.send(
                      HttpRequest.newBuilder(base.resolve("/api/v1/reader/authors/" + handle))
                          .build(),
                      BodyHandlers.ofString())
                  .body());
      assertEquals(1, wallLive.path("featured").size());
      assertEquals(1, wallLive.path("total").asInt());

      // Unpublish frees featured slot, removes public surfaces, keeps draft editable, slug & date
      var unpublished = send(http, author, post + "/publication", "DELETE", 4L, null);
      assertEquals(200, unpublished.statusCode());
      var unpubJson = json.readTree(unpublished.body());
      assertEquals("draft", unpubJson.path("status").asText());
      assertTrue(unpubJson.path("featuredPosition").isNull());
      assertEquals("lifecycle-slug", unpubJson.path("slug").asText());
      assertEquals(originalDate, unpubJson.path("firstPublishedAt").asText());
      assertEquals(5L, unpubJson.path("revision").asLong());

      // Cannot unpublish a draft -> 409
      assertEquals(409, send(http, author, post + "/publication", "DELETE", 5L, null).statusCode());

      var wallAfterUnpublish =
          json.readTree(
              http.send(
                      HttpRequest.newBuilder(base.resolve("/api/v1/reader/authors/" + handle))
                          .build(),
                      BodyHandlers.ofString())
                  .body());
      assertEquals(0, wallAfterUnpublish.path("featured").size());
      assertEquals(0, wallAfterUnpublish.path("total").asInt());
      assertEquals(0, wallAfterUnpublish.path("tags").size());
      assertEquals(
          "missing",
          json.readTree(
                  http.send(
                          HttpRequest.newBuilder(
                                  base.resolve(
                                      "/api/v1/reader/authors/" + handle + "/posts/lifecycle-slug"))
                              .build(),
                          BodyHandlers.ofString())
                      .body())
              .path("state")
              .asText());

      // Republish reuses saved slug and original firstPublishedAt even if request tries new slug
      var repub =
          send(http, author, post + "/publication", "PUT", 5L, "{\"slug\":\"ignored-new-slug\"}");
      assertEquals(200, repub.statusCode());
      var repubJson = json.readTree(repub.body());
      assertEquals("lifecycle-slug", repubJson.path("slug").asText());
      assertEquals(originalDate, repubJson.path("firstPublishedAt").asText());
      assertEquals(6L, repubJson.path("revision").asLong());

      // Feature again then archive -> clears publication & featured, blocks draft/publish/feature
      assertEquals(
          200,
          send(http, author, post + "/featured-position", "PUT", 6L, "{\"position\":2}")
              .statusCode());
      var archived = send(http, author, post + "/archive", "POST", 7L, null);
      assertEquals(200, archived.statusCode());
      var archivedJson = json.readTree(archived.body());
      assertEquals("archived", archivedJson.path("status").asText());
      assertTrue(archivedJson.path("featuredPosition").isNull());
      assertEquals(8L, archivedJson.path("revision").asLong());

      // Archived blocks edits, publication, featuring, and second archive -> 409
      assertEquals(
          409,
          send(http, author, post + "/draft", "PUT", 8L, document("Blocked edit")).statusCode());
      assertEquals(409, send(http, author, post + "/publication", "PUT", 8L, "{}").statusCode());
      assertEquals(
          409,
          send(http, author, post + "/featured-position", "PUT", 8L, "{\"position\":1}")
              .statusCode());
      assertEquals(409, send(http, author, post + "/archive", "POST", 8L, null).statusCode());

      // Restore returns to draft, republish preserves slug & firstPublishedAt
      var restored = send(http, author, post + "/restore", "POST", 8L, null);
      assertEquals(200, restored.statusCode());
      assertEquals("draft", json.readTree(restored.body()).path("status").asText());
      assertEquals(409, send(http, author, post + "/restore", "POST", 9L, null).statusCode());

      var repubAfterRestore = send(http, author, post + "/publication", "PUT", 9L, "{}");
      assertEquals(200, repubAfterRestore.statusCode());
      var finalPub = json.readTree(repubAfterRestore.body());
      assertEquals("lifecycle-slug", finalPub.path("slug").asText());
      assertEquals(originalDate, finalPub.path("firstPublishedAt").asText());
    }
  }

  @Test
  void deletesTerminallyWithMinimalTombstonePreservingSlugClaimsAndBlockingRecreate()
      throws Exception {
    UUID author = OwnerApi.author(database);
    String handle = handleFor(author);
    UUID postId = UUID.randomUUID();
    String post = "/posts/" + postId;
    try (var http = HttpClient.newHttpClient()) {
      assertEquals(
          200,
          send(http, author, "/posts", "POST", null, "{\"id\":\"" + postId + "\"}").statusCode());
      assertEquals(
          200,
          send(http, author, post + "/draft", "PUT", 1L, document("Doomed post")).statusCode());
      assertEquals(
          200,
          send(http, author, post + "/publication", "PUT", 2L, "{\"slug\":\"retired-slug\"}")
              .statusCode());
      assertEquals(
          200,
          send(http, author, post + "/featured-position", "PUT", 3L, "{\"position\":1}")
              .statusCode());

      // Precondition checks on delete
      assertEquals(428, send(http, author, post, "DELETE", null, null).statusCode());
      assertEquals(412, send(http, author, post, "DELETE", 3L, null).statusCode());

      assertEquals(204, send(http, author, post, "DELETE", 4L, null).statusCode());
      assertEquals(404, send(http, author, post, "GET", null, null).statusCode());
      assertEquals(404, send(http, author, post, "DELETE", 5L, null).statusCode());
      assertEquals(
          404,
          send(http, author, "/posts", "POST", null, "{\"id\":\"" + postId + "\"}").statusCode());

      var list = json.readTree(send(http, author, "/posts", "GET", null, null).body());
      assertEquals(0, list.path("posts").size());

      var article =
          json.readTree(
              http.send(
                      HttpRequest.newBuilder(
                              base.resolve(
                                  "/api/v1/reader/authors/" + handle + "/posts/retired-slug"))
                          .build(),
                      BodyHandlers.ofString())
                  .body());
      assertEquals("missing", article.path("state").asText());

      // Minimal tombstone retained, working_drafts & publications removed, slug claim preserved
      try (var connection = database.getConnection()) {
        try (var q =
            connection.prepareStatement(
                "SELECT lifecycle_state_code, slug, first_published_at, featured_position FROM posts WHERE id = ?")) {
          q.setObject(1, postId);
          try (var row = q.executeQuery()) {
            assertTrue(row.next());
            assertEquals(3, row.getInt("lifecycle_state_code"));
            assertEquals(null, row.getString("slug"));
            assertEquals(null, row.getObject("first_published_at"));
            assertEquals(null, row.getObject("featured_position"));
          }
        }
        try (var q =
            connection.prepareStatement("SELECT count(*) FROM working_drafts WHERE post_id = ?")) {
          q.setObject(1, postId);
          try (var row = q.executeQuery()) {
            row.next();
            assertEquals(0, row.getInt(1));
          }
        }
      }

      // Another post by the same author cannot claim the deleted post's slug
      UUID second = UUID.randomUUID();
      assertEquals(
          200,
          send(http, author, "/posts", "POST", null, "{\"id\":\"" + second + "\"}").statusCode());
      assertEquals(
          200,
          send(http, author, "/posts/" + second + "/draft", "PUT", 1L, document("Second"))
              .statusCode());
      assertEquals(
          409,
          send(
                  http,
                  author,
                  "/posts/" + second + "/publication",
                  "PUT",
                  2L,
                  "{\"slug\":\"retired-slug\"}")
              .statusCode());
      assertFalse(
          json.readTree(
                  send(
                          http,
                          author,
                          "/posts/" + second + "/publication?suggestFor=Retired%20Slug",
                          "GET",
                          null,
                          null)
                      .body())
              .path("slug")
              .asText()
              .equals("retired-slug"));
    }
  }

  private String handleFor(UUID author) throws Exception {
    try (var connection = database.getConnection();
        var query = connection.prepareStatement("SELECT handle FROM authors WHERE id = ?")) {
      query.setObject(1, author);
      try (var row = query.executeQuery()) {
        row.next();
        return row.getString(1);
      }
    }
  }

  private static String document(String title) {
    return """
        {"title":"%s","description":"Lifecycle description","contentFormatVersion":1,
         "tagLabels":["Lifecycle"],
         "blocks":[{"id":"body","type":"text","text":"Lifecycle body"}]}
        """
        .formatted(title);
  }

  private HttpResponse<String> send(
      HttpClient http, UUID author, String path, String method, Long revision, String body)
      throws Exception {
    var req = OwnerApi.request(base, key, author, path).header("Content-Type", "application/json");
    if (revision != null) {
      req.header("If-Match", "\"revision-" + revision + "\"");
    }
    return http.send(
        req.method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body))
            .build(),
        BodyHandlers.ofString());
  }
}
