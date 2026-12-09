package com.zukx.features.engagement;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.support.AuthorPublishingFixtures.Seed;
import com.zukx.support.EngagementWorld;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class CommentLikesTest {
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

  @Test
  void likeAndUnlikeAreIdempotent() throws Exception {
    Seed post = world.post();
    UUID author = world.reader();
    UUID liker = world.reader();
    UUID id = world.say(author, post.postId(), null, "Likeable");
    String path = "/posts/" + post.postId() + "/comments/" + id + "/like";
    for (int i = 0; i < 2; i++) {
      var liked = world.call(liker, "PUT", path, null);
      assertEquals(200, liked.statusCode());
      assertEquals(true, world.read(liked).path("liked").asBoolean());
      assertEquals(1, world.read(liked).path("likeCount").asInt());
    }
    for (int i = 0; i < 2; i++) {
      var unliked = world.call(liker, "DELETE", path, null);
      assertEquals(200, unliked.statusCode());
      assertEquals(false, world.read(unliked).path("liked").asBoolean());
      assertEquals(0, world.read(unliked).path("likeCount").asInt());
    }
  }

  @Test
  void answers404ForRemovedMissingOrForeignComments() throws Exception {
    Seed post = world.post();
    Seed other = world.post();
    UUID author = world.reader();
    UUID liker = world.reader();
    UUID id = world.say(author, post.postId(), null, "Soon gone");
    world.call(author, "DELETE", "/posts/" + post.postId() + "/comments/" + id, null);
    String removed = "/posts/" + post.postId() + "/comments/" + id + "/like";
    assertEquals(404, world.call(liker, "PUT", removed, null).statusCode());
    assertEquals(
        200,
        world.call(liker, "DELETE", removed, null).statusCode(),
        "Unliking stays allowed so a like can never get stuck");
    assertEquals(
        404,
        world
            .call(
                liker,
                "PUT",
                "/posts/" + post.postId() + "/comments/" + UUID.randomUUID() + "/like",
                null)
            .statusCode());
    UUID live = world.say(author, post.postId(), null, "Live");
    assertEquals(
        404,
        world
            .call(liker, "PUT", "/posts/" + other.postId() + "/comments/" + live + "/like", null)
            .statusCode(),
        "A comment can only be liked through its own post");
  }

  @Test
  void requiresASession() throws Exception {
    Seed post = world.post();
    UUID author = world.reader();
    UUID id = world.say(author, post.postId(), null, "Quiet");
    String path = "/posts/" + post.postId() + "/comments/" + id + "/like";
    assertEquals(401, world.call(null, "PUT", path, null).statusCode());
    assertEquals(
        0, world.count("SELECT count(*) FROM notifications WHERE recipient_id = ?", author));
  }

  @Test
  void aNewLikeNotifiesTheCommentsAuthorOncePerLiker() throws Exception {
    Seed post = world.post();
    UUID author = world.reader();
    UUID liker = world.reader();
    UUID id = world.say(author, post.postId(), null, "Likeable");
    String path = "/posts/" + post.postId() + "/comments/" + id + "/like";
    String match =
        "SELECT count(*) FROM notifications WHERE recipient_id = ? AND actor_id = ?"
            + " AND kind_code = 4 AND comment_id = ? AND post_id = ? AND read_at IS NULL";

    world.call(liker, "PUT", path, null);
    world.call(liker, "PUT", path, null);
    assertEquals(1, world.count(match, author, liker, id, post.postId()));
    assertEquals(
        1,
        world.count(
            "SELECT count(*) FROM notification_outbox o JOIN notifications n"
                + " ON n.id = o.notification_id WHERE n.comment_id = ? AND n.kind_code = 4",
            id));

    world.call(liker, "DELETE", path, null);
    world.call(liker, "PUT", path, null);
    assertEquals(1, world.count(match, author, liker, id, post.postId()));

    UUID another = world.reader();
    world.call(another, "PUT", path, null);
    assertEquals(
        2,
        world.count(
            "SELECT count(*) FROM notifications WHERE recipient_id = ? AND kind_code = 4", author),
        "Each liker gets their own item");
    assertEquals(
        0, world.count("SELECT count(*) FROM notifications WHERE recipient_id = ?", liker));
  }

  @Test
  void likingAReplyNotifiesTheReplysAuthorNotTheArticleAuthor() throws Exception {
    Seed post = world.post();
    UUID parentAuthor = world.reader();
    UUID replier = world.reader();
    UUID liker = world.reader();
    UUID parent = world.say(parentAuthor, post.postId(), null, "Parent");
    UUID reply = world.say(replier, post.postId(), parent, "Reply");
    long articleAuthorBefore =
        world.count("SELECT count(*) FROM notifications WHERE recipient_id = ?", post.authorId());

    world.call(liker, "PUT", "/posts/" + post.postId() + "/comments/" + reply + "/like", null);

    assertEquals(
        1,
        world.count(
            "SELECT count(*) FROM notifications WHERE recipient_id = ? AND kind_code = 4"
                + " AND comment_id = ? AND actor_id = ?",
            replier,
            reply,
            liker));
    assertEquals(
        articleAuthorBefore,
        world.count("SELECT count(*) FROM notifications WHERE recipient_id = ?", post.authorId()));
  }

  @Test
  void likingYourOwnCommentIsNotNotified() throws Exception {
    Seed post = world.post();
    UUID author = world.reader();
    UUID id = world.say(author, post.postId(), null, "Mine");
    world.call(author, "PUT", "/posts/" + post.postId() + "/comments/" + id + "/like", null);
    assertEquals(
        0, world.count("SELECT count(*) FROM notifications WHERE recipient_id = ?", author));
  }
}
