package com.zukx.features.readership;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.features.posts.PostLifecycleService;
import com.zukx.features.profile.ProfileService;
import com.zukx.features.publishing.ReadTime;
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
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

@QuarkusTest
class ReadershipResourceTest {
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @Inject ReadStartToken tokens;
  @Inject PostLifecycleService lifecycle;
  @Inject ProfileService profiles;
  @TestHTTPResource URI base;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  @Test
  void aVisitorIsCountedOnceNoMatterHowOftenTheyReturn() throws Exception {
    Seed post = seed();
    UUID guest = UUID.randomUUID();
    for (int i = 0; i < 3; i++) {
      assertTrue(view(null, guest, post).path("track").asBoolean());
    }
    assertCounts(post, 1, 0);
    assertEquals(3, scalar("SELECT view_count FROM post_views WHERE post_id = ?", post.postId()));
    view(null, UUID.randomUUID(), post);
    assertCounts(post, 2, 0);
  }

  @Test
  void authorViewDisablesTrackingAndRecordsNothing() throws Exception {
    Seed post = seed();
    JsonNode result = view(post.authorId(), null, post);
    assertFalse(result.path("track").asBoolean(true));
    assertFalse(result.has("start"));
    assertCounts(post, 0, 0);
    assertEquals(0, scalar("SELECT count(*) FROM post_views WHERE post_id = ?", post.postId()));
  }

  @Test
  void authorCountsRejectGuestAndOtherAccount() throws Exception {
    Seed post = seed();
    assertEquals(403, send(null, null, "GET", post, "readership", null).statusCode());
    assertEquals(
        403, send(OwnerApi.author(database), null, "GET", post, "readership", null).statusCode());
    assertCounts(post, 0, 0);
  }

  @Test
  void elapsedTimeCannotBeClaimedBeforeItPasses() throws Exception {
    Seed post = seed();
    UUID guest = UUID.randomUUID();
    String start = view(null, guest, post).path("start").asText();
    assertRejected("time", read(null, guest, post, start, 100, 30));
    assertCounts(post, 1, 0);
    assertEquals(
        0, scalar("SELECT count(*) FROM post_engagement WHERE post_id = ?", post.postId()));
  }

  @Test
  void aTokenForAnotherPostOrVisitorIsRefused() throws Exception {
    Seed first = seed();
    Seed second = seed();
    UUID guest = UUID.randomUUID();
    String start = start(first, "a_" + guest, 30);
    assertRejected("token", read(null, guest, second, start, 100, 10));
    assertRejected("token", read(null, UUID.randomUUID(), first, start, 100, 10));
    assertRejected("token", read(null, guest, first, start + "invalid", 100, 10));
    assertCounts(first, 0, 0);
    assertCounts(second, 0, 0);
  }

  @Test
  void expiredTokenIsRefused() throws Exception {
    Seed post = seed();
    UUID guest = UUID.randomUUID();
    String start = start(post, "a_" + guest, ReadStartToken.LIFETIME_SECONDS + 1);
    assertRejected("expired", read(null, guest, post, start, 100, 10));
    assertCounts(post, 0, 0);
  }

  @Test
  void aCookielessReadUsesTheTokenVisitorAndOnlyCountsOnce() throws Exception {
    Seed post = seed();
    UUID guest = UUID.randomUUID();
    view(null, guest, post);
    String start = start(post, "a_" + guest, 30);
    assertRejected("scroll", read(null, guest, post, start, 74, 10));
    assertRead(read(null, null, post, start, 75, 10));
    assertRead(read(null, guest, post, start, 100, 12));
    assertCounts(post, 1, 1);
    assertRows(post, "a_" + guest);
  }

  @Test
  void aReadCreatesAMissingViewAndUpdatesBothCachedCounts() throws Exception {
    Seed post = seed();
    UUID guest = UUID.randomUUID();
    assertCounts(post, 0, 0);
    assertRead(read(null, guest, post, start(post, "a_" + guest, 30), 100, 10));
    assertCounts(post, 1, 1);
    assertRows(post, "a_" + guest);
  }

  @Test
  void viewAndReadRightAfterSignInCreditOneAccount() throws Exception {
    Seed post = seed();
    UUID guest = UUID.randomUUID();
    UUID account = OwnerApi.author(database);
    view(null, guest, post);
    String guestStart = start(post, "a_" + guest, 30);
    var signedInView = view(account, guest, post);
    assertEquals("u_" + account, tokens.verify(signedInView.path("start").asText()).visitor());
    assertRead(read(account, guest, post, guestStart, 100, 10));
    assertRead(read(account, null, post, start(post, "u_" + account, 30), 100, 10));
    assertCounts(post, 1, 1);
    assertRows(post, "u_" + account);
  }

  @Test
  void aGuestTokenStillCountsAfterSignInOnceTheGuestCookieIsGone() throws Exception {
    Seed post = seed();
    UUID guest = UUID.randomUUID();
    UUID account = OwnerApi.author(database);
    view(null, guest, post);
    view(account, guest, seed());
    assertRead(read(account, null, post, start(post, "a_" + guest, 30), 100, 10));
    assertCounts(post, 1, 1);
    assertRows(post, "u_" + account);
  }

  @Test
  void aSignedInReaderCannotCreditAGuestOrBeatTheClockWithAnotherToken() throws Exception {
    Seed post = seed();
    UUID account = OwnerApi.author(database);
    String someoneElse = start(post, "a_" + UUID.randomUUID(), 5);
    assertRejected("time", read(account, null, post, someoneElse, 100, 30));
    assertRead(read(account, null, post, someoneElse, 100, 10));
    assertCounts(post, 1, 1);
    assertRows(post, "u_" + account);
  }

  @Test
  void anUnpublishedArticleStopsCountingAtOnce() throws Exception {
    Seed post = seed();
    UUID guest = UUID.randomUUID();
    view(null, guest, post);
    String start = start(post, "a_" + guest, 30);
    lifecycle.apply(
        post.authorId(), post.postId(), revision(post), PostLifecycleService.Action.UNPUBLISH);
    assertEquals(404, send(null, guest, "POST", post, "view", null).statusCode());
    assertEquals(404, read(null, guest, post, start, 100, 10).statusCode());
  }

  @Test
  void aPrivateAuthorsArticlesStopCountingAtOnce() throws Exception {
    Seed post = seed();
    UUID guest = UUID.randomUUID();
    view(null, guest, post);
    profiles.visibility(post.authorId(), new ProfileService.Visibility("private"));
    assertEquals(404, send(null, guest, "POST", post, "view", null).statusCode());
  }

  @Test
  void readThresholdIsHalfTheReadingTimeBetweenTenSecondsAndTwentyMinutes() {
    assertEquals(10, ReadTime.threshold(0));
    assertEquals(10, ReadTime.threshold(12));
    assertEquals(51, ReadTime.threshold(101));
    assertEquals(1200, ReadTime.threshold(2400));
    assertEquals(1200, ReadTime.threshold(4 * 60 * 60));
  }

  @Test
  void aReadCanBeTheFirstRequestAfterSignIn() throws Exception {
    Seed post = seed();
    UUID guest = UUID.randomUUID();
    UUID account = OwnerApi.author(database);
    view(null, guest, post);
    assertRead(read(account, guest, post, start(post, "a_" + guest, 30), 100, 10));
    assertCounts(post, 1, 1);
    assertRows(post, "u_" + account);
  }

  @Test
  void concurrentMergesCollapseDuplicateViewsAndReadsAndKeepTheEarliestRead() throws Exception {
    Seed post = seed();
    UUID guest = UUID.randomUUID();
    UUID account = OwnerApi.author(database);
    assertRead(read(null, guest, post, start(post, "a_" + guest, 30), 100, 10));
    assertRead(read(account, null, post, start(post, "u_" + account, 30), 100, 10));
    assertCounts(post, 2, 2);
    try (var connection = database.getConnection();
        var update =
            connection.prepareStatement(
                "UPDATE post_engagement SET read_at = '2026-01-01Z' WHERE visitor_id = ?")) {
      update.setString(1, "a_" + guest);
      update.executeUpdate();
    }

    try (var http = HttpClient.newHttpClient()) {
      var first =
          http.sendAsync(
              request(account, guest, "POST", post, "view", null), BodyHandlers.ofString());
      var second =
          http.sendAsync(
              request(account, guest, "POST", post, "view", null), BodyHandlers.ofString());
      CompletableFuture.allOf(first, second).join();
      assertEquals(200, first.join().statusCode());
      assertEquals(200, second.join().statusCode());
    }
    assertCounts(post, 1, 1);
    assertRows(post, "u_" + account);
    assertEquals(
        1,
        scalar(
            "SELECT count(*) FROM post_engagement WHERE post_id = ? AND read_at = '2026-01-01Z'",
            post.postId()));
  }

  @Test
  void mergeCarriesACompletedGuestReadOntoAnExistingAccountView() throws Exception {
    Seed post = seed();
    UUID guest = UUID.randomUUID();
    UUID account = OwnerApi.author(database);
    view(account, null, post);
    assertRead(read(null, guest, post, start(post, "a_" + guest, 30), 100, 10));
    view(account, guest, post);
    assertCounts(post, 1, 1);
    assertRows(post, "u_" + account);
  }

  @Test
  void mergeDropsGuestStatsOnTheAccountsOwnArticle() throws Exception {
    Seed own = seed();
    Seed other = seed();
    UUID guest = UUID.randomUUID();
    assertRead(read(null, guest, own, start(own, "a_" + guest, 30), 100, 10));
    assertCounts(own, 1, 1);

    view(own.authorId(), guest, other);
    assertCounts(own, 0, 0);
    assertEquals(0, scalar("SELECT count(*) FROM post_views WHERE post_id = ?", own.postId()));
    assertEquals(0, scalar("SELECT count(*) FROM post_engagement WHERE post_id = ?", own.postId()));
  }

  @Test
  void readTimeIncludesProseCodeAndTaperedImages() throws Exception {
    var blocks = json.createArrayNode();
    for (String type : new String[] {"heading", "text", "block-quote", "bulleted-list"}) {
      blocks.addObject().put("type", type).put("text", "word ".repeat(55));
    }
    blocks.addObject().put("type", "code").put("text", "word ".repeat(110));
    for (int i = 0; i < 12; i++) {
      blocks.addObject().put("type", "image");
    }
    assertEquals(201, ReadTime.seconds(blocks));
  }

  @Test
  void anImagesOnlyFixtureComputesReadTimeAndRequiresAtLeastTenSeconds() throws Exception {
    Seed post = seed();
    try (var connection = database.getConnection();
        var update =
            connection.prepareStatement(
                "UPDATE publications SET blocks = jsonb_build_array(jsonb_build_object('id', 'image-1', 'type', 'image', 'assetId', ?::uuid)) WHERE post_id = ?")) {
      update.setObject(1, post.assetId());
      update.setObject(2, post.postId());
      update.executeUpdate();
    }
    try (var http = HttpClient.newHttpClient()) {
      var response =
          http.send(
              HttpRequest.newBuilder(
                      base.resolve(
                          "/api/v1/reader/authors/" + post.handle() + "/posts/" + post.slug()))
                  .GET()
                  .build(),
              BodyHandlers.ofString());
      assertEquals(200, response.statusCode());
      assertEquals(12, json.readTree(response.body()).path("readSeconds").asInt());
      assertEquals(10, json.readTree(response.body()).path("readThresholdSeconds").asInt());
    }

    UUID guest = UUID.randomUUID();
    String start = start(post, "a_" + guest, 30);
    assertRejected("time", read(null, guest, post, start, 100, 9));
    assertRead(read(null, guest, post, start, 100, 10));
  }

  @Test
  void viewRequiresAnIdentityAndAGuestCannotLike() throws Exception {
    Seed post = seed();
    assertEquals(401, send(null, null, "POST", post, "view", null).statusCode());
    assertEquals(401, send(null, UUID.randomUUID(), "PUT", post, "like", null).statusCode());
    assertRejected("token", read(null, null, post, "", 100, 10));
  }

  private JsonNode view(UUID account, UUID guest, Seed post) throws Exception {
    var response = send(account, guest, "POST", post, "view", null);
    assertEquals(200, response.statusCode(), response.body());
    return json.readTree(response.body());
  }

  private String start(Seed post, String visitor, long age) {
    return tokens.issue(post.postId(), visitor, Instant.now().getEpochSecond() - age);
  }

  private HttpResponse<String> read(
      UUID account, UUID guest, Seed post, String start, int scroll, int seconds) throws Exception {
    return send(
        account,
        guest,
        "POST",
        post,
        "read",
        json.writeValueAsString(
            Map.of("scrollPercent", scroll, "activeSeconds", seconds, "start", start)));
  }

  private void assertRead(HttpResponse<String> response) throws Exception {
    assertEquals(200, response.statusCode(), response.body());
    assertEquals(json.readTree("{\"read\":true}"), json.readTree(response.body()));
  }

  private void assertRejected(String reason, HttpResponse<String> response) throws Exception {
    assertEquals(422, response.statusCode(), response.body());
    assertEquals(reason, json.readTree(response.body()).path("reason").asText());
  }

  private void assertCounts(Seed post, long views, long reads) throws Exception {
    var response = send(post.authorId(), null, "GET", post, "readership", null);
    assertEquals(200, response.statusCode(), response.body());
    var counts = json.readTree(response.body());
    assertEquals(views, counts.path("uniqueViews").asLong(-1));
    assertEquals(reads, counts.path("reads").asLong(-1));
  }

  private void assertRows(Seed post, String visitor) throws SQLException {
    assertEquals(1, scalar("SELECT count(*) FROM post_views WHERE post_id = ?", post.postId()));
    assertEquals(
        1, scalar("SELECT count(*) FROM post_engagement WHERE post_id = ?", post.postId()));
    assertEquals(
        1,
        scalar(
            "SELECT count(*) FROM post_views WHERE post_id = ? AND visitor_id = ?",
            post.postId(),
            visitor));
    assertEquals(
        1,
        scalar(
            "SELECT count(*) FROM post_engagement WHERE post_id = ? AND visitor_id = ? AND is_read",
            post.postId(),
            visitor));
  }

  private HttpResponse<String> send(
      UUID account, UUID guest, String method, Seed post, String route, String body)
      throws Exception {
    try (var http = HttpClient.newHttpClient()) {
      return http.send(request(account, guest, method, post, route, body), BodyHandlers.ofString());
    }
  }

  private HttpRequest request(
      UUID account, UUID guest, String method, Seed post, String route, String body)
      throws Exception {
    return EngagementApi.visit(
        base, key, account, guest, method, "/posts/" + post.postId() + "/" + route, body);
  }

  private long scalar(String sql, Object... inputs) throws SQLException {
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

  private long revision(Seed post) throws SQLException {
    return scalar("SELECT revision FROM posts WHERE id = ?", post.postId());
  }

  private Seed seed() throws SQLException {
    try (var connection = database.getConnection()) {
      connection.setAutoCommit(false);
      Seed seed = AuthorPublishingFixtures.seedPublishedPost(connection);
      connection.commit();
      return seed;
    }
  }
}
