package com.zukx.features.engagement;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.features.engagement.service.NotificationBoundary;
import com.zukx.support.AuthorPublishingFixtures.Seed;
import com.zukx.support.EngagementWorld;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class MarkAllReadBoundaryTest {
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @Inject NotificationBoundary boundary;
  @TestHTTPResource URI base;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  EngagementWorld world;

  @BeforeEach
  void world() {
    world = new EngagementWorld(database, json, base, key);
  }

  private String token(UUID account) throws Exception {
    var response = world.call(account, "GET", "/me/notifications", null);
    return world.read(response).path("markAllThrough").asText();
  }

  private int readAll(UUID account, String through) throws Exception {
    return world
        .call(account, "POST", "/me/notifications/read-all", "{\"through\":\"" + through + "\"}")
        .statusCode();
  }

  @Test
  void aNotificationCreatedAfterTheListWasIssuedStaysUnread() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    world.say(reader, post.postId(), null, "One");
    world.say(reader, post.postId(), null, "Two");
    String through = token(post.authorId());
    world.say(reader, post.postId(), null, "Three arrives later");

    var response =
        world.call(
            post.authorId(),
            "POST",
            "/me/notifications/read-all",
            "{\"through\":\"" + through + "\"}");
    assertEquals(200, response.statusCode());
    JsonNode body = world.read(response);
    assertEquals(2, body.path("marked").asInt());
    assertEquals(1, body.path("unread").asInt());
    assertEquals(
        1,
        world.count(
            "SELECT count(*) FROM notifications WHERE recipient_id = ? AND read_at IS NULL",
            post.authorId()));
  }

  @Test
  void replayingTheSameBoundaryMarksNothingNew() throws Exception {
    Seed post = world.post();
    world.say(world.reader(), post.postId(), null, "One");
    String through = token(post.authorId());
    assertEquals(
        1,
        world
            .read(
                world.call(
                    post.authorId(),
                    "POST",
                    "/me/notifications/read-all",
                    "{\"through\":\"" + through + "\"}"))
            .path("marked")
            .asInt());
    assertEquals(
        0,
        world
            .read(
                world.call(
                    post.authorId(),
                    "POST",
                    "/me/notifications/read-all",
                    "{\"through\":\"" + through + "\"}"))
            .path("marked")
            .asInt());
  }

  @Test
  void forgedTamperedExpiredAndForeignTokensAreRejected() throws Exception {
    Seed post = world.post();
    UUID other = world.reader();
    world.say(other, post.postId(), null, "One");
    String valid = token(post.authorId());

    assertEquals(422, readAll(post.authorId(), "not-a-token"));
    assertEquals(422, readAll(post.authorId(), "AAAA.AAAA"));
    String[] parts = valid.split("\\.");
    assertEquals(
        422,
        readAll(
            post.authorId(), parts[0] + "." + parts[1].substring(0, parts[1].length() - 2) + "AA"));
    String big =
        boundary.issue(
            post.authorId(), Long.MAX_VALUE - 1, Instant.now().plus(Duration.ofMinutes(5)));
    assertEquals(200, readAll(post.authorId(), big), "A genuine signature is accepted");
    String expired = boundary.issue(post.authorId(), 1, Instant.now().minusSeconds(1));
    assertEquals(422, readAll(post.authorId(), expired));
    String foreign = boundary.issue(other, 1_000_000, Instant.now().plus(Duration.ofMinutes(5)));
    assertEquals(
        422, readAll(post.authorId(), foreign), "A token minted for someone else is rejected");
    assertEquals(
        422, world.call(post.authorId(), "POST", "/me/notifications/read-all", "{}").statusCode());
    assertEquals(
        422, world.call(post.authorId(), "POST", "/me/notifications/read-all", null).statusCode());
  }

  @Test
  void theTokenLivesFifteenMinutes() throws Exception {
    Seed post = world.post();
    String token = token(post.authorId());
    Instant expiry = boundary.expiry(token);
    long seconds = Duration.between(Instant.now(), expiry).toSeconds();
    assertEquals(true, seconds > 14 * 60 && seconds <= 15 * 60, "expires in " + seconds + "s");
  }
}
