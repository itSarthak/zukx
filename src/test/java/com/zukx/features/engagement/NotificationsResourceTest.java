package com.zukx.features.engagement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.features.engagement.service.AvatarTone;
import com.zukx.support.AuthorPublishingFixtures.Seed;
import com.zukx.support.EngagementWorld;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.sql.SQLException;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class NotificationsResourceTest {
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @TestHTTPResource URI base;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  EngagementWorld world;

  @BeforeEach
  void world() {
    world = new EngagementWorld(database, json, base, key);
  }

  private JsonNode get(UUID account, String path) throws Exception {
    var response = world.call(account, "GET", path, null);
    assertEquals(200, response.statusCode(), response.body());
    assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
    return world.read(response);
  }

  private void setVisibility(UUID author, int code) throws SQLException {
    try (var connection = database.getConnection();
        var update =
            connection.prepareStatement("UPDATE authors SET visibility_code = ? WHERE id = ?")) {
      update.setInt(1, code);
      update.setObject(2, author);
      update.executeUpdate();
    }
  }

  @Test
  void theActorCarriesTheirProfileImageUnlessTheAccountIsPrivate() throws Exception {
    Seed post = world.post();
    UUID asset = UUID.randomUUID();
    UUID reader = world.readerWithPhoto(asset);
    world.say(reader, post.postId(), null, "Nice piece");

    JsonNode actor = get(post.authorId(), "/me/notifications").path("items").get(0).path("actor");
    assertEquals(asset.toString(), actor.path("avatarAssetId").asText());

    world.setVisibility(reader, 2);
    actor = get(post.authorId(), "/me/notifications").path("items").get(0).path("actor");
    assertFalse(actor.has("avatarAssetId"), "A private account's image is not handed out");
    assertTrue(actor.path("avatarSeed").asInt(-1) >= 0, "A stand-in illustration seed is sent");
  }

  @Test
  void listsNewestFirstWithCountsAndAnUnreadFilter() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    world.say(reader, post.postId(), null, "First comment");
    world.say(reader, post.postId(), null, "Second comment");

    JsonNode inbox = get(post.authorId(), "/me/notifications");
    assertEquals(2, inbox.path("items").size());
    assertEquals(2, inbox.path("counts").path("unread").asInt());
    assertEquals(2, inbox.path("counts").path("all").asInt());
    assertFalse(inbox.path("markAllThrough").asText().isEmpty());
    JsonNode newest = inbox.path("items").get(0);
    assertEquals("post_comment", newest.path("kind").asText());
    assertTrue(newest.path("available").asBoolean());
    assertFalse(newest.path("read").asBoolean());
    assertEquals("Second comment", newest.path("excerpt").asText());
    assertEquals("Fixture", newest.path("actor").path("displayName").asText());
    assertEquals(AvatarTone.of(reader), newest.path("actor").path("avatarTone").asInt());
    assertFalse(newest.path("postTitle").asText().isBlank());
    assertFalse(inbox.toString().contains("@example.test"));

    assertEquals(2, get(post.authorId(), "/me/notifications/unread-count").path("unread").asInt());
    var read =
        world.call(
            post.authorId(),
            "PUT",
            "/me/notifications/" + newest.path("id").asText() + "/read",
            null);
    assertEquals(200, read.statusCode());
    JsonNode unread = get(post.authorId(), "/me/notifications?unread=true");
    assertEquals(1, unread.path("items").size());
    assertEquals("First comment", unread.path("items").get(0).path("excerpt").asText());
    assertEquals(1, unread.path("counts").path("unread").asInt());
    assertEquals(2, unread.path("counts").path("all").asInt());
  }

  @Test
  void likeItemsShowTheLikerAndLeadToTheLikedTarget() throws Exception {
    Seed post = world.post();
    UUID author = world.reader();
    UUID liker = world.reader();
    UUID comment = world.say(author, post.postId(), null, "A comment worth liking");
    world.call(liker, "PUT", "/posts/" + post.postId() + "/like", null);
    world.call(liker, "PUT", "/posts/" + post.postId() + "/comments/" + comment + "/like", null);

    JsonNode articleLike = get(post.authorId(), "/me/notifications").path("items").get(0);
    assertEquals("post_like", articleLike.path("kind").asText());
    assertTrue(articleLike.path("available").asBoolean());
    assertFalse(articleLike.has("excerpt"), "An article like has no excerpt");
    assertEquals("Fixture", articleLike.path("actor").path("displayName").asText());
    var read =
        world.call(
            post.authorId(),
            "PUT",
            "/me/notifications/" + articleLike.path("id").asText() + "/read",
            null);
    assertEquals(
        "/@" + post.handle() + "/" + post.slug(),
        world.read(read).path("targetUrl").asText(),
        "An article like opens the article itself");

    JsonNode commentLike = get(author, "/me/notifications").path("items").get(0);
    assertEquals("comment_like", commentLike.path("kind").asText());
    assertEquals("A comment worth liking", commentLike.path("excerpt").asText());
    read =
        world.call(
            author, "PUT", "/me/notifications/" + commentLike.path("id").asText() + "/read", null);
    assertEquals(
        "/@" + post.handle() + "/" + post.slug() + "#comment-" + comment,
        world.read(read).path("targetUrl").asText());
  }

  @Test
  void aLikeOnARemovedCommentBecomesUnavailable() throws Exception {
    Seed post = world.post();
    UUID author = world.reader();
    UUID liker = world.reader();
    UUID comment = world.say(author, post.postId(), null, "Soon gone");
    world.call(liker, "PUT", "/posts/" + post.postId() + "/comments/" + comment + "/like", null);
    world.call(author, "DELETE", "/posts/" + post.postId() + "/comments/" + comment, null);

    JsonNode item = get(author, "/me/notifications").path("items").get(0);
    assertFalse(item.path("available").asBoolean());
    assertFalse(item.has("kind"));
  }

  @Test
  void truncatesLongExcerpts() throws Exception {
    Seed post = world.post();
    world.say(world.reader(), post.postId(), null, "x".repeat(400));
    String excerpt =
        get(post.authorId(), "/me/notifications").path("items").get(0).path("excerpt").asText();
    assertTrue(excerpt.codePointCount(0, excerpt.length()) <= 140, excerpt.length() + "");
    assertTrue(excerpt.endsWith("…"));
  }

  @Test
  void pagesWithAKeysetCursorBoundToTheAccount() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    for (int i = 0; i < 3; i++) {
      world.say(reader, post.postId(), null, "Comment " + i);
    }
    JsonNode first = get(post.authorId(), "/me/notifications?limit=2");
    assertEquals(2, first.path("items").size());
    String cursor = first.path("nextCursor").asText();
    JsonNode second = get(post.authorId(), "/me/notifications?limit=2&cursor=" + cursor);
    assertEquals(1, second.path("items").size());
    assertEquals("Comment 0", second.path("items").get(0).path("excerpt").asText());
    assertTrue(second.path("nextCursor").isNull());
    assertEquals(
        422, world.call(reader, "GET", "/me/notifications?cursor=" + cursor, null).statusCode());
  }

  @Test
  void readingIsIdempotentAndReturnsTheCanonicalDeepLink() throws Exception {
    Seed post = world.post();
    UUID id = world.say(world.reader(), post.postId(), null, "Deep link");
    String notification =
        get(post.authorId(), "/me/notifications").path("items").get(0).path("id").asText();
    for (int i = 0; i < 2; i++) {
      var response =
          world.call(post.authorId(), "PUT", "/me/notifications/" + notification + "/read", null);
      assertEquals(200, response.statusCode());
      JsonNode body = world.read(response);
      assertTrue(body.path("read").asBoolean());
      assertEquals(
          "/@" + post.handle() + "/" + post.slug() + "#comment-" + id,
          body.path("targetUrl").asText());
    }
    assertEquals(0, get(post.authorId(), "/me/notifications/unread-count").path("unread").asInt());
    assertEquals(
        1,
        world.count(
            "SELECT count(*) FROM notifications WHERE id = ?::uuid AND read_at IS NOT NULL",
            notification));
  }

  @Test
  void onlyTheRecipientCanReadOrSeeANotification() throws Exception {
    Seed post = world.post();
    world.say(world.reader(), post.postId(), null, "Private to the author");
    String notification =
        get(post.authorId(), "/me/notifications").path("items").get(0).path("id").asText();
    UUID stranger = world.reader();
    assertEquals(
        404,
        world
            .call(stranger, "PUT", "/me/notifications/" + notification + "/read", null)
            .statusCode());
    assertEquals(0, get(stranger, "/me/notifications").path("items").size());
    assertEquals(0, get(stranger, "/me/notifications/unread-count").path("unread").asInt());
    assertEquals(
        404,
        world
            .call(post.authorId(), "PUT", "/me/notifications/" + UUID.randomUUID() + "/read", null)
            .statusCode());
    assertEquals(401, world.call(null, "GET", "/me/notifications", null).statusCode());
  }

  @Test
  void anUnavailableTargetIsRedactedAndComesBackWhenPublicAgain() throws Exception {
    Seed post = world.post();
    world.say(world.reader(), post.postId(), null, "Visible only while public");
    setVisibility(post.authorId(), 2);

    JsonNode hidden = get(post.authorId(), "/me/notifications").path("items").get(0);
    assertFalse(hidden.path("available").asBoolean());
    assertEquals(
        java.util.Set.of("id", "createdAt", "read", "available"),
        java.util.stream.StreamSupport.stream(
                java.util.Spliterators.spliteratorUnknownSize(hidden.fieldNames(), 0), false)
            .collect(java.util.stream.Collectors.toSet()));
    var read =
        world.call(
            post.authorId(),
            "PUT",
            "/me/notifications/" + hidden.path("id").asText() + "/read",
            null);
    assertEquals(200, read.statusCode());
    assertTrue(world.read(read).path("targetUrl").isNull());
    assertFalse(read.body().contains("Visible only"));

    setVisibility(post.authorId(), 1);
    JsonNode back = get(post.authorId(), "/me/notifications").path("items").get(0);
    assertTrue(back.path("available").asBoolean());
    assertEquals("Visible only while public", back.path("excerpt").asText());
  }

  @Test
  void aRemovedCommentBecomesUnavailable() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    UUID id = world.say(reader, post.postId(), null, "Regretted");
    world.call(reader, "DELETE", "/posts/" + post.postId() + "/comments/" + id, null);
    JsonNode item = get(post.authorId(), "/me/notifications").path("items").get(0);
    assertFalse(item.path("available").asBoolean());
    assertFalse(item.has("excerpt"));
    assertFalse(item.has("actor"));
    assertFalse(item.has("postTitle"));
  }
}
