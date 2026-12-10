package com.zukx.features.engagement.live;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.support.AuthorPublishingFixtures.Seed;
import com.zukx.support.EngagementWorld;
import io.agroal.api.AgroalDataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The sender and recovery against the real test database and a recording provider. */
@QuarkusTest
@TestProfile(LiveProfile.class)
class NotificationDispatcherTest {
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @Inject RecordingPublisher provider;
  @Inject OutboxRecovery recovery;
  @Inject NotificationDispatcher dispatcher;
  @Inject Event<NotificationCreated> announce;
  @TestHTTPResource URI base;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  EngagementWorld world;

  @BeforeEach
  void world() {
    world = new EngagementWorld(database, json, base, key);
    provider.reset();
  }

  private long outbox(UUID comment, String where) throws Exception {
    return world.count(
        "SELECT count(*) FROM notification_outbox o JOIN notifications n ON n.id = o.notification_id"
            + " WHERE n.comment_id = ? AND "
            + where,
        comment);
  }

  private static void eventually(Callable<Boolean> condition) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
    while (System.nanoTime() < deadline) {
      if (condition.call()) {
        return;
      }
      Thread.sleep(25);
    }
    throw new AssertionError("Condition not met in time");
  }

  /** Other tests leave pending rows behind and a sweep handles all of them, so look at one. */
  private List<Signal> announced(UUID notification) {
    return provider.signals(Signal.INBOX_CHANGED).stream()
        .filter(signal -> notification.toString().equals(signal.payload().get("notificationId")))
        .toList();
  }

  private UUID notificationOf(UUID comment) throws Exception {
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement("SELECT id FROM notifications WHERE comment_id = ?")) {
      query.setObject(1, comment);
      try (var rows = query.executeQuery()) {
        assertTrue(rows.next());
        return rows.getObject(1, UUID.class);
      }
    }
  }

  @Test
  void aCommentIsAnnouncedToItsRecipientAndTheRowIsRecorded() throws Exception {
    Seed post = world.post();
    UUID comment = world.say(world.reader(), post.postId(), null, "Nice article");

    eventually(() -> outbox(comment, "o.state = 2 AND o.published_at IS NOT NULL") == 1);
    List<Signal> sent = provider.signals(Signal.INBOX_CHANGED);
    assertEquals(1, sent.size());
    assertEquals("notifications:" + post.authorId(), sent.get(0).topic());
    assertEquals(notificationOf(comment).toString(), sent.get(0).payload().get("notificationId"));
    assertEquals(1, sent.get(0).payload().size(), "The signal carries the id and nothing else");
  }

  @Test
  void aRolledBackTransactionAnnouncesNothing() throws Exception {
    UUID recipient = world.reader();
    UUID ghost = UUID.randomUUID();
    QuarkusTransaction.begin();
    announce.fire(new NotificationCreated(ghost, recipient));
    QuarkusTransaction.rollback();
    Thread.sleep(300);
    assertTrue(provider.signals().isEmpty(), "Nothing may be sent for a rolled-back write");

    QuarkusTransaction.requiringNew()
        .run(() -> announce.fire(new NotificationCreated(ghost, recipient)));
    eventually(() -> provider.signals(Signal.INBOX_CHANGED).size() == 1);
  }

  @Test
  void aFailedSendIsRetriedUntilItSucceeds() throws Exception {
    Seed post = world.post();
    provider.failNext(2);
    UUID comment = world.say(world.reader(), post.postId(), null, "Retry me");

    eventually(() -> outbox(comment, "o.state = 2") == 1);
    assertEquals(1, outbox(comment, "o.attempts = 2 AND o.last_error_code IS NULL"));
    assertEquals(1, provider.signals(Signal.INBOX_CHANGED).size());
    assertEquals(3, provider.requests(), "Two failures, then the one that worked");
  }

  @Test
  void aSendThatKeepsFailingEndsAsFailedAfterFourTries() throws Exception {
    Seed post = world.post();
    provider.failAlways(true);
    UUID comment = world.say(world.reader(), post.postId(), null, "Never arrives");

    eventually(() -> outbox(comment, "o.state = 4") == 1);
    assertEquals(1, outbox(comment, "o.attempts = 4 AND o.last_error_code = 'http_503'"));
    assertTrue(provider.signals().isEmpty());
    assertTrue(dispatcher.stats().failedForGood() >= 1);
  }

  @Test
  void theBreakerHoldsRowsInsteadOfBurningTheirAttempts() throws Exception {
    provider.failAlways(true);
    Seed post = world.post();
    // Three rows fail one request in a row, which opens the breaker for half a second.
    UUID first = world.say(world.reader(), post.postId(), null, "One");
    eventually(() -> provider.requests() >= 3);
    UUID second = world.say(world.reader(), post.postId(), null, "Two");
    provider.failAlways(false);

    eventually(() -> outbox(second, "o.state = 2") == 1);
    eventually(() -> outbox(first, "o.state = 2") == 1);
    assertEquals(
        0,
        outbox(second, "o.attempts > 0"),
        "A row held by the open breaker keeps its attempts at zero");
  }

  @Test
  void recoveryResendsAPendingRowAndSkipsOneWhoseCommentWasRemoved() throws Exception {
    Seed post = world.post();
    UUID kept = world.say(world.reader(), post.postId(), null, "Still here");
    UUID removed = world.say(world.reader(), post.postId(), null, "Soon gone");
    eventually(() -> outbox(kept, "o.state = 2") == 1 && outbox(removed, "o.state = 2") == 1);

    // Pretend the process died before the results were saved.
    for (UUID comment : List.of(kept, removed)) {
      try (var connection = database.getConnection();
          var update =
              connection.prepareStatement(
                  "UPDATE notification_outbox SET state = 1, published_at = NULL,"
                      + " next_attempt_at = now() FROM notifications n"
                      + " WHERE n.id = notification_id AND n.comment_id = ?")) {
        update.setObject(1, comment);
        update.executeUpdate();
      }
    }
    try (var connection = database.getConnection();
        var update =
            connection.prepareStatement(
                "UPDATE comments SET removed_at = now(), body = '' WHERE id = ?")) {
      update.setObject(1, removed);
      update.executeUpdate();
    }
    provider.reset();

    assertTrue(recovery.sweep() >= 2);
    eventually(() -> outbox(kept, "o.state = 2") == 1 && outbox(removed, "o.state = 3") == 1);
    assertEquals(1, outbox(removed, "o.last_error_code = 'ineligible'"));
    assertEquals(1, announced(notificationOf(kept)).size());
    assertTrue(announced(notificationOf(removed)).isEmpty(), "Nothing for a removed comment");
  }

  @Test
  void recoveryExpiresRowsThatWaitedTooLongInsteadOfSendingThem() throws Exception {
    Seed post = world.post();
    UUID comment = world.say(world.reader(), post.postId(), null, "Old news");
    eventually(() -> outbox(comment, "o.state = 2") == 1);
    try (var connection = database.getConnection();
        var update =
            connection.prepareStatement(
                "UPDATE notification_outbox SET state = 1, published_at = NULL,"
                    + " created_at = now() - interval '1 hour', next_attempt_at = now()"
                    + " FROM notifications n WHERE n.id = notification_id AND n.comment_id = ?")) {
      update.setObject(1, comment);
      update.executeUpdate();
    }
    provider.reset();

    recovery.sweep();
    assertEquals(1, outbox(comment, "o.state = 3 AND o.last_error_code = 'expired'"));
    Thread.sleep(200);
    assertTrue(announced(notificationOf(comment)).isEmpty(), "An expired row is never sent");
  }

  @Test
  void likesOnOneArticleBecomeOneToastWithACount() throws Exception {
    Seed post = world.post();
    world.call(post.authorId(), "PATCH", "/me/profile", "{\"liveActivityToasts\":true}");
    for (int i = 0; i < 3; i++) {
      assertEquals(
          200,
          world
              .call(world.reader(), "PUT", "/posts/" + post.postId() + "/like", null)
              .statusCode());
    }

    eventually(
        () ->
            provider.signals(Signal.ACTIVITY_LIKE).stream()
                    .mapToInt(signal -> Integer.parseInt(signal.payload().get("count")))
                    .sum()
                == 3);
    var toasts = provider.signals(Signal.ACTIVITY_LIKE);
    assertTrue(toasts.size() <= 2, "Likes within the window are grouped, not sent one by one");
    assertEquals("notifications:" + post.authorId(), toasts.get(0).topic());
    assertEquals(post.postId().toString(), toasts.get(0).payload().get("postId"));
  }

  @Test
  void anAuthorWhoDidNotOptInGetsTheInboxSignalButNoToast() throws Exception {
    Seed post = world.post();
    world.call(world.reader(), "PUT", "/posts/" + post.postId() + "/like", null);

    eventually(() -> !provider.signals(Signal.INBOX_CHANGED).isEmpty());
    Thread.sleep(600);
    assertFalse(
        provider.signals().stream()
            .anyMatch(signal -> signal.event().equals(Signal.ACTIVITY_LIKE)));
  }
}
