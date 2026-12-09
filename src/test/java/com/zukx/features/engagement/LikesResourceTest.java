package com.zukx.features.engagement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.features.posts.PostLifecycleService;
import com.zukx.support.AuthorPublishingFixtures;
import com.zukx.support.AuthorPublishingFixtures.Seed;
import com.zukx.support.EngagementApi;
import com.zukx.support.OwnerApi;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

@QuarkusTest
class LikesResourceTest {
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @Inject PostLifecycleService lifecycle;
  @TestHTTPResource URI base;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  @Test
  void likeAndUnlikeAreIdempotentAndReturnTheCount() throws Exception {
    Seed post = seed();
    UUID reader = OwnerApi.author(database);
    try (var http = HttpClient.newHttpClient()) {
      for (int i = 0; i < 2; i++) {
        var liked = put(http, reader, post.postId());
        assertEquals(200, liked.statusCode());
        assertEquals("no-store", liked.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals(true, json.readTree(liked.body()).path("liked").asBoolean());
        assertEquals(1, json.readTree(liked.body()).path("likeCount").asInt());
      }
      for (int i = 0; i < 2; i++) {
        var unliked = delete(http, reader, post.postId());
        assertEquals(200, unliked.statusCode());
        assertEquals(false, json.readTree(unliked.body()).path("liked").asBoolean());
        assertEquals(0, json.readTree(unliked.body()).path("likeCount").asInt());
      }
    }
  }

  @Test
  void concurrentLikesFromTwoSessionsOfOneAccountLeaveOneRow() throws Exception {
    Seed post = seed();
    UUID reader = OwnerApi.author(database);
    var pool = Executors.newFixedThreadPool(8);
    try (var http = HttpClient.newHttpClient()) {
      var tasks =
          java.util.stream.IntStream.range(0, 8)
              .<Callable<Integer>>mapToObj(i -> () -> put(http, reader, post.postId()).statusCode())
              .toList();
      for (var result : pool.invokeAll(tasks)) {
        assertEquals(200, result.get());
      }
      assertEquals(1, count("SELECT count(*) FROM post_likes WHERE post_id = ?", post.postId()));
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void countsLikesFromDifferentReadersAndReportsViewerState() throws Exception {
    Seed post = seed();
    UUID first = OwnerApi.author(database);
    UUID second = OwnerApi.author(database);
    try (var http = HttpClient.newHttpClient()) {
      put(http, first, post.postId());
      put(http, second, post.postId());

      JsonNode asFirst = engagement(http, first, post.postId());
      assertEquals(2, asFirst.path("likeCount").asInt());
      assertEquals(0, asFirst.path("commentCount").asInt());
      assertTrue(asFirst.path("viewer").path("liked").asBoolean());
      assertFalse(asFirst.path("viewer").path("bookmarked").asBoolean());

      JsonNode guest = engagement(http, null, post.postId());
      assertEquals(2, guest.path("likeCount").asInt());
      assertTrue(guest.path("viewer").isNull(), "Guests get no viewer state");
    }
  }

  @Test
  void answers404ForUnavailablePostsOnEveryRoute() throws Exception {
    Seed archived = seed();
    lifecycle.apply(
        archived.authorId(),
        archived.postId(),
        revision(archived.postId()),
        PostLifecycleService.Action.ARCHIVE);
    UUID reader = OwnerApi.author(database);
    try (var http = HttpClient.newHttpClient()) {
      assertEquals(404, put(http, reader, archived.postId()).statusCode());
      assertEquals(404, engagementResponse(http, reader, archived.postId()).statusCode());
      assertEquals(404, engagementResponse(http, null, UUID.randomUUID()).statusCode());
    }
  }

  @Test
  void unlikingStillWorksAfterTheArticleIsHiddenAndRevealsNoCount() throws Exception {
    Seed post = seed();
    UUID reader = OwnerApi.author(database);
    try (var http = HttpClient.newHttpClient()) {
      assertEquals(200, put(http, reader, post.postId()).statusCode());
      lifecycle.apply(
          post.authorId(),
          post.postId(),
          revision(post.postId()),
          PostLifecycleService.Action.ARCHIVE);
      var unliked = delete(http, reader, post.postId());
      assertEquals(200, unliked.statusCode());
      assertEquals(false, json.readTree(unliked.body()).path("liked").asBoolean());
      assertEquals(0, json.readTree(unliked.body()).path("likeCount").asInt());
      assertEquals(
          0,
          count(
              "SELECT count(*) FROM post_likes WHERE post_id = ? AND author_id = ?",
              post.postId(),
              reader));
    }
  }

  @Test
  void aGuestAskingWhoLikedAnArticleGetsA401NotA500() throws Exception {
    Seed post = seed();
    try (var http = HttpClient.newHttpClient()) {
      var guest = likers(http, null, post.postId(), "");
      assertEquals(401, guest.statusCode());
    }
  }

  @Test
  void requiresASessionToWriteAndAServiceAssertionToRead() throws Exception {
    Seed post = seed();
    try (var http = HttpClient.newHttpClient()) {
      var guestWrite =
          http.send(
              EngagementApi.send(base, key, null, "PUT", "/posts/" + post.postId() + "/like", null),
              BodyHandlers.discarding());
      assertEquals(401, guestWrite.statusCode());
      var unsigned =
          http.send(
              EngagementApi.unsigned(base, "GET", "/posts/" + post.postId() + "/engagement"),
              BodyHandlers.discarding());
      assertEquals(401, unsigned.statusCode());
    }
  }

  @Test
  void limitsLikesToSixtyPerMinutePerAccount() throws Exception {
    Seed post = seed();
    UUID reader = OwnerApi.author(database);
    try (var http = HttpClient.newHttpClient()) {
      for (int i = 0; i < 60; i++) {
        assertEquals(200, put(http, reader, post.postId()).statusCode());
      }
      var limited = put(http, reader, post.postId());
      assertEquals(429, limited.statusCode());
      assertNotNull(limited.headers().firstValue("Retry-After").orElse(null));
      assertEquals(200, put(http, OwnerApi.author(database), post.postId()).statusCode());
    }
  }

  @Test
  void aNewLikeNotifiesThePostAuthorOncePerLiker() throws Exception {
    Seed post = seed();
    UUID reader = OwnerApi.author(database);
    String match =
        "SELECT count(*) FROM notifications WHERE recipient_id = ? AND actor_id = ?"
            + " AND kind_code = 3 AND post_id = ? AND comment_id IS NULL AND read_at IS NULL";
    try (var http = HttpClient.newHttpClient()) {
      put(http, reader, post.postId());
      put(http, reader, post.postId());
      assertEquals(1, count(match, post.authorId(), reader, post.postId()));
      assertEquals(
          1,
          count(
              "SELECT count(*) FROM notification_outbox o JOIN notifications n"
                  + " ON n.id = o.notification_id WHERE n.post_id = ? AND n.kind_code = 3"
                  + " AND o.state = 1",
              post.postId()));

      delete(http, reader, post.postId());
      put(http, reader, post.postId());
      assertEquals(
          1,
          count(match, post.authorId(), reader, post.postId()),
          "Liking again after an unlike does not notify twice");
      assertEquals(0, count("SELECT count(*) FROM notifications WHERE recipient_id = ?", reader));
    }
  }

  @Test
  void anAuthorCannotLikeTheirOwnArticle() throws Exception {
    Seed post = seed();
    try (var http = HttpClient.newHttpClient()) {
      assertEquals(403, put(http, post.authorId(), post.postId()).statusCode());
      assertEquals(0, count("SELECT count(*) FROM post_likes WHERE post_id = ?", post.postId()));
      assertEquals(
          0, count("SELECT count(*) FROM notifications WHERE recipient_id = ?", post.authorId()));
      assertEquals(200, delete(http, post.authorId(), post.postId()).statusCode());
    }
  }

  @Test
  void theAuthorSeesWhoLikedNewestFirstAndOthersGetANotFound() throws Exception {
    Seed post = seed();
    UUID first = OwnerApi.author(database);
    UUID second = OwnerApi.author(database);
    try (var http = HttpClient.newHttpClient()) {
      put(http, first, post.postId());
      Thread.sleep(5);
      put(http, second, post.postId());

      var likers = likers(http, post.authorId(), post.postId(), "");
      assertEquals(200, likers.statusCode(), likers.body());
      var body = new com.fasterxml.jackson.databind.ObjectMapper().readTree(likers.body());
      assertEquals(2, body.path("total").asInt());
      assertEquals(2, body.path("items").size());
      assertTrue(body.path("items").get(0).has("displayName"));
      assertTrue(body.path("items").get(0).has("likedAt"));
      assertFalse(likers.body().contains("@"), "No email or id is handed out");

      var page = likers(http, post.authorId(), post.postId(), "?limit=1");
      var one = new com.fasterxml.jackson.databind.ObjectMapper().readTree(page.body());
      assertEquals(1, one.path("items").size());
      var next = one.path("nextCursor").asText();
      assertFalse(next.isEmpty());
      var rest =
          new com.fasterxml.jackson.databind.ObjectMapper()
              .readTree(
                  likers(http, post.authorId(), post.postId(), "?limit=1&cursor=" + next).body());
      assertEquals(1, rest.path("items").size());
      assertTrue(rest.path("nextCursor").isNull() || rest.path("nextCursor").isMissingNode());
      assertNotEquals(
          one.path("items").get(0).path("likedAt").asText(),
          rest.path("items").get(0).path("likedAt").asText());

      assertEquals(404, likers(http, first, post.postId(), "").statusCode());
      assertEquals(404, likers(http, OwnerApi.author(database), post.postId(), "").statusCode());
    }
  }

  @Test
  void theEngagementViewerStateSaysWhetherYouAreTheAuthor() throws Exception {
    Seed post = seed();
    UUID reader = OwnerApi.author(database);
    try (var http = HttpClient.newHttpClient()) {
      var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
      for (var who : java.util.Map.of(post.authorId(), true, reader, false).entrySet()) {
        var response =
            http.send(
                EngagementApi.send(
                    base,
                    key,
                    who.getKey(),
                    "GET",
                    "/posts/" + post.postId() + "/engagement",
                    null),
                BodyHandlers.ofString());
        assertEquals(
            who.getValue(),
            mapper.readTree(response.body()).path("viewer").path("isAuthor").asBoolean());
      }
    }
  }

  // --- helpers ---

  private HttpResponse<String> likers(HttpClient http, UUID account, UUID post, String query)
      throws Exception {
    return http.send(
        EngagementApi.send(base, key, account, "GET", "/posts/" + post + "/likes" + query, null),
        BodyHandlers.ofString());
  }

  private HttpResponse<String> put(HttpClient http, UUID reader, UUID post) throws Exception {
    return http.send(
        EngagementApi.send(base, key, reader, "PUT", "/posts/" + post + "/like", null),
        BodyHandlers.ofString());
  }

  private HttpResponse<String> delete(HttpClient http, UUID reader, UUID post) throws Exception {
    return http.send(
        EngagementApi.send(base, key, reader, "DELETE", "/posts/" + post + "/like", null),
        BodyHandlers.ofString());
  }

  private HttpResponse<String> engagementResponse(HttpClient http, UUID reader, UUID post)
      throws Exception {
    return http.send(
        EngagementApi.get(base, key, reader, "/posts/" + post + "/engagement"),
        BodyHandlers.ofString());
  }

  private JsonNode engagement(HttpClient http, UUID reader, UUID post) throws Exception {
    var response = engagementResponse(http, reader, post);
    assertEquals(200, response.statusCode());
    return json.readTree(response.body());
  }

  private Seed seed() throws SQLException {
    try (var connection = database.getConnection()) {
      connection.setAutoCommit(false);
      Seed seed = AuthorPublishingFixtures.seedPublishedPost(connection);
      connection.commit();
      return seed;
    }
  }

  private long revision(UUID post) throws SQLException {
    return count("SELECT revision FROM posts WHERE id = ?", post);
  }

  private long count(String sql, Object... inputs) throws SQLException {
    try (var connection = database.getConnection();
        var query = connection.prepareStatement(sql)) {
      for (int i = 0; i < inputs.length; i++) {
        query.setObject(i + 1, inputs[i]);
      }
      try (var rows = query.executeQuery()) {
        rows.next();
        return rows.getLong(1);
      }
    }
  }
}
