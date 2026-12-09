package com.zukx.features.engagement;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.features.engagement.service.CommentService;
import com.zukx.support.AuthorPublishingFixtures.Seed;
import com.zukx.support.EngagementWorld;
import io.agroal.api.AgroalDataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class NotificationCreationTest {
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @Inject CommentService comments;
  @TestHTTPResource URI base;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  EngagementWorld world;

  @BeforeEach
  void world() {
    world = new EngagementWorld(database, json, base, key);
  }

  private long notifications(UUID recipient) throws Exception {
    return world.count("SELECT count(*) FROM notifications WHERE recipient_id = ?", recipient);
  }

  @Test
  void aRootCommentNotifiesThePostAuthorWithAnOutboxRow() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    UUID id = world.say(reader, post.postId(), null, "Nice article");

    assertEquals(1, notifications(post.authorId()));
    assertEquals(
        1,
        world.count(
            "SELECT count(*) FROM notifications WHERE recipient_id = ? AND actor_id = ?"
                + " AND comment_id = ? AND kind_code = 1 AND post_id = ? AND read_at IS NULL",
            post.authorId(),
            reader,
            id,
            post.postId()));
    assertEquals(
        1,
        world.count(
            "SELECT count(*) FROM notification_outbox o JOIN notifications n ON n.id = o.notification_id"
                + " WHERE n.comment_id = ? AND o.state = 1 AND o.attempts = 0",
            id));
  }

  @Test
  void aReplyNotifiesOnlyTheParentsAuthor() throws Exception {
    Seed post = world.post();
    UUID first = world.reader();
    UUID second = world.reader();
    UUID parent = world.say(first, post.postId(), null, "Parent");
    long authorBefore = notifications(post.authorId());
    UUID reply = world.say(second, post.postId(), parent, "Reply");

    assertEquals(1, world.count("SELECT count(*) FROM notifications WHERE comment_id = ?", reply));
    assertEquals(
        1,
        world.count(
            "SELECT count(*) FROM notifications WHERE comment_id = ? AND recipient_id = ?"
                + " AND kind_code = 2 AND actor_id = ?",
            reply,
            first,
            second));
    assertEquals(authorBefore, notifications(post.authorId()), "The article author is not told");
  }

  @Test
  void nobodyIsNotifiedAboutTheirOwnActions() throws Exception {
    Seed post = world.post();
    UUID parent = world.say(post.authorId(), post.postId(), null, "From the author");
    world.say(post.authorId(), post.postId(), parent, "Replying to myself");
    assertEquals(0, notifications(post.authorId()));
    assertEquals(
        0,
        world.count(
            "SELECT count(*) FROM notification_outbox"
                + " WHERE notification_id IN (SELECT id FROM notifications WHERE post_id = ?)",
            post.postId()));
  }

  @Test
  void aReplayDoesNotCreateASecondNotification() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    UUID id = UUID.randomUUID();
    assertEquals(201, world.comment(reader, post.postId(), id, null, "Once").statusCode());
    assertEquals(200, world.comment(reader, post.postId(), id, null, "Once").statusCode());
    assertEquals(1, notifications(post.authorId()));
    assertEquals(
        1,
        world.count(
            "SELECT count(*) FROM notification_outbox WHERE notification_id IN"
                + " (SELECT id FROM notifications WHERE comment_id = ?)",
            id));
  }

  @Test
  void theNotificationRollsBackWithItsComment() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    UUID id = UUID.randomUUID();
    QuarkusTransaction.begin();
    try {
      comments.create(reader, post.postId(), id, null, "Rolled back");
    } finally {
      QuarkusTransaction.rollback();
    }
    assertEquals(0, world.count("SELECT count(*) FROM comments WHERE id = ?", id));
    assertEquals(0, world.count("SELECT count(*) FROM notifications WHERE comment_id = ?", id));
    assertEquals(
        0,
        world.count(
            "SELECT count(*) FROM notification_outbox o"
                + " JOIN notifications n ON n.id = o.notification_id WHERE n.comment_id = ?",
            id));
  }
}
