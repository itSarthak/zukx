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
import java.util.List;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

@QuarkusTest
class FeaturedPostsIT {
  @TestHTTPResource URI base;
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  @Test
  void enforcesSlotLocksExpectedOccupantsAndConcurrentReplacementRaces() throws Exception {
    UUID author = OwnerApi.author(database);
    String handle = handleFor(author);
    try (var http = HttpClient.newHttpClient()) {
      UUID draftId = createDraft(http, author, "Draft only");
      UUID p1 = createAndPublish(http, author, "First", "first");
      UUID p2 = createAndPublish(http, author, "Second", "second");
      UUID p3 = createAndPublish(http, author, "Third", "third");
      UUID p4 = createAndPublish(http, author, "Fourth", "fourth");

      // Missing If-Match -> 428; stale If-Match -> 412; invalid position -> 422; draft -> 409
      assertEquals(428, feature(http, author, p1, null, "{\"position\":1}").statusCode());
      assertEquals(412, feature(http, author, p1, 1L, "{\"position\":1}").statusCode());
      assertEquals(422, feature(http, author, p1, 3L, "{\"position\":4}").statusCode());
      assertEquals(409, feature(http, author, draftId, 2L, "{\"position\":1}").statusCode());

      // Expected occupant supplied for empty slot -> 409
      assertEquals(
          409,
          feature(http, author, p1, 3L, "{\"position\":1,\"expectedOccupantId\":\"" + p2 + "\"}")
              .statusCode());

      // Feature p1, p2, p3 into slots 1, 2, 3
      assertEquals(200, feature(http, author, p1, 3L, "{\"position\":1}").statusCode());
      assertEquals(200, feature(http, author, p2, 3L, "{\"position\":2}").statusCode());
      assertEquals(200, feature(http, author, p3, 3L, "{\"position\":3}").statusCode());

      // Attempting to take occupied slot 2 without expectedOccupantId or wrong occupant -> 409
      assertEquals(409, feature(http, author, p4, 3L, "{\"position\":2}").statusCode());
      assertEquals(
          409,
          feature(http, author, p4, 3L, "{\"position\":2,\"expectedOccupantId\":\"" + p1 + "\"}")
              .statusCode());

      // Race two concurrent replacements on slot 2 expecting p2: one wins, one conflicts
      UUID p5 = createAndPublish(http, author, "Fifth", "fifth");
      var reqA =
          featureRequest(author, p4, 3L, "{\"position\":2,\"expectedOccupantId\":\"" + p2 + "\"}");
      var reqB =
          featureRequest(author, p5, 3L, "{\"position\":2,\"expectedOccupantId\":\"" + p2 + "\"}");
      var futA = http.sendAsync(reqA, BodyHandlers.ofString());
      var futB = http.sendAsync(reqB, BodyHandlers.ofString());
      var resA = futA.get();
      var resB = futB.get();

      List<Integer> codes = List.of(resA.statusCode(), resB.statusCode());
      assertTrue(
          codes.contains(200) && codes.contains(409), "Expected [200, 409] but got " + codes);
      var winner = resA.statusCode() == 200 ? resA : resB;
      UUID winnerId = resA.statusCode() == 200 ? p4 : p5;
      var winnerJson = json.readTree(winner.body());
      assertEquals(winnerId.toString(), winnerJson.path("id").asText());
      assertEquals(2, winnerJson.path("featuredPosition").asInt());
      assertEquals(4L, winnerJson.path("revision").asLong());
      assertEquals(2, winnerJson.path("affected").size());

      // Check displaced p2 now has featuredPosition=null and revision=5
      var p2Detail =
          json.readTree(
              http.send(
                      OwnerApi.request(base, key, author, "/posts/" + p2).GET().build(),
                      BodyHandlers.ofString())
                  .body());
      assertTrue(p2Detail.path("featuredPosition").isNull());
      assertEquals(5L, p2Detail.path("revision").asLong());

      // Reader wall shows slots 1, 2, 3 in order with winner at slot 2
      var wall =
          json.readTree(
              http.send(
                      HttpRequest.newBuilder(base.resolve("/api/v1/reader/authors/" + handle))
                          .build(),
                      BodyHandlers.ofString())
                  .body());
      assertEquals(3, wall.path("featured").size());
      assertEquals("first", wall.path("featured").get(0).path("slug").asText());
      assertEquals(
          winnerId == p4 ? "fourth" : "fifth", wall.path("featured").get(1).path("slug").asText());
      assertEquals("third", wall.path("featured").get(2).path("slug").asText());

      // Clear featured slot on winner
      var cleared = feature(http, author, winnerId, 4L, "{\"position\":null}");
      assertEquals(200, cleared.statusCode());
      assertTrue(json.readTree(cleared.body()).path("featuredPosition").isNull());
      assertEquals(5L, json.readTree(cleared.body()).path("revision").asLong());

      var wallAfterClear =
          json.readTree(
              http.send(
                      HttpRequest.newBuilder(base.resolve("/api/v1/reader/authors/" + handle))
                          .build(),
                      BodyHandlers.ofString())
                  .body());
      assertEquals(2, wallAfterClear.path("featured").size());
      assertFalse(
          wallAfterClear.path("featured").toString().contains(winnerId == p4 ? "fourth" : "fifth"));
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

  private UUID createDraft(HttpClient http, UUID author, String title) throws Exception {
    UUID id = UUID.randomUUID();
    assertEquals(
        200, send(http, author, "/posts", "POST", null, "{\"id\":\"" + id + "\"}").statusCode());
    String doc =
        """
        {"title":"%s","description":"Description","contentFormatVersion":1,
         "tagLabels":[],"blocks":[{"id":"b1","type":"text","text":"Body text"}]}
        """
            .formatted(title);
    assertEquals(200, send(http, author, "/posts/" + id + "/draft", "PUT", 1L, doc).statusCode());
    return id;
  }

  private UUID createAndPublish(HttpClient http, UUID author, String title, String slug)
      throws Exception {
    UUID id = createDraft(http, author, title);
    assertEquals(
        200,
        send(
                http,
                author,
                "/posts/" + id + "/publication",
                "PUT",
                2L,
                "{\"slug\":\"" + slug + "\"}")
            .statusCode());
    return id;
  }

  private HttpResponse<String> feature(
      HttpClient http, UUID author, UUID postId, Long revision, String body) throws Exception {
    return http.send(featureRequest(author, postId, revision, body), BodyHandlers.ofString());
  }

  private HttpRequest featureRequest(UUID author, UUID postId, Long revision, String body)
      throws Exception {
    var req =
        OwnerApi.request(base, key, author, "/posts/" + postId + "/featured-position")
            .header("Content-Type", "application/json");
    if (revision != null) {
      req.header("If-Match", "\"revision-" + revision + "\"");
    }
    return req.PUT(BodyPublishers.ofString(body)).build();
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
