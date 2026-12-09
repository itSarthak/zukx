package com.zukx.features.engagement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
class AuthorSignalsTest {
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

  private long signals(UUID post) throws Exception {
    return world.count("SELECT count(*) FROM author_activity_signals WHERE post_id = ?", post);
  }

  private void toggle(UUID author, boolean on) throws Exception {
    var response =
        world.call(author, "PATCH", "/me/profile", "{\"liveActivityToasts\":" + on + "}");
    assertEquals(200, response.statusCode(), response.body());
    assertEquals(on, world.read(response).path("liveActivityToasts").asBoolean());
  }

  @Test
  void theSettingDefaultsToOffAndPersistsThroughTheProfile() throws Exception {
    Seed post = world.post();
    var profile = world.read(world.call(post.authorId(), "GET", "/me", null));
    assertFalse(profile.path("liveActivityToasts").asBoolean());
    toggle(post.authorId(), true);
    assertTrue(
        world
            .read(world.call(post.authorId(), "GET", "/me", null))
            .path("liveActivityToasts")
            .asBoolean());
    toggle(post.authorId(), false);
    assertFalse(
        world
            .read(world.call(post.authorId(), "GET", "/me", null))
            .path("liveActivityToasts")
            .asBoolean());
  }

  @Test
  void updatingOnlyTheSettingLeavesTheRestOfTheProfileAlone() throws Exception {
    Seed post = world.post();
    world.call(post.authorId(), "PATCH", "/me/profile", "{\"bio\":\"Keep this\"}");
    toggle(post.authorId(), true);
    assertEquals(
        "Keep this",
        world.read(world.call(post.authorId(), "GET", "/me", null)).path("bio").asText());
    assertEquals(
        422,
        world
            .call(post.authorId(), "PATCH", "/me/profile", "{\"liveActivityToasts\":\"yes\"}")
            .statusCode());
  }

  @Test
  void aLikeCreatesASignalOnlyWhenTheSettingIsOn() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    String like = "/posts/" + post.postId() + "/like";

    world.call(reader, "PUT", like, null);
    assertEquals(0, signals(post.postId()), "Off by default");

    toggle(post.authorId(), true);
    world.call(world.reader(), "PUT", like, null);
    assertEquals(1, signals(post.postId()));
    assertEquals(
        1,
        world.count(
            "SELECT count(*) FROM author_activity_signals WHERE post_id = ? AND author_id = ?"
                + " AND kind_code = 1 AND state = 1",
            post.postId(),
            post.authorId()));

    world.call(reader, "PUT", like, null);
    assertEquals(1, signals(post.postId()), "A repeated like does not signal again");
    world.call(reader, "DELETE", like, null);
    assertEquals(1, signals(post.postId()), "An unlike never signals");

    toggle(post.authorId(), false);
    world.call(world.reader(), "PUT", like, null);
    assertEquals(1, signals(post.postId()), "Off again");
  }

  @Test
  void unlikingAndLikingAgainNeverSignalsTheAuthorAgain() throws Exception {
    Seed post = world.post();
    toggle(post.authorId(), true);
    UUID reader = world.reader();
    String like = "/posts/" + post.postId() + "/like";

    world.call(reader, "PUT", like, null);
    assertEquals(1, signals(post.postId()));
    for (int cycle = 0; cycle < 3; cycle++) {
      world.call(reader, "DELETE", like, null);
      world.call(reader, "PUT", like, null);
    }
    assertEquals(1, signals(post.postId()), "A like cycle by one reader toasts once, ever");

    world.call(world.reader(), "PUT", like, null);
    assertEquals(2, signals(post.postId()), "A different reader still toasts");
  }

  @Test
  void theOwnersOwnLikeAndCommentsNeverSignal() throws Exception {
    Seed post = world.post();
    toggle(post.authorId(), true);
    world.call(post.authorId(), "PUT", "/posts/" + post.postId() + "/like", null);
    world.say(world.reader(), post.postId(), null, "A comment");
    world.say(post.authorId(), post.postId(), null, "My comment");
    assertEquals(0, signals(post.postId()));
  }

  @Test
  void aSignalCarriesNoActorOrText() throws Exception {
    Seed post = world.post();
    toggle(post.authorId(), true);
    world.call(world.reader(), "PUT", "/posts/" + post.postId() + "/like", null);
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement(
                "SELECT column_name FROM information_schema.columns WHERE table_name = 'author_activity_signals'");
        var rows = query.executeQuery()) {
      var names = new java.util.HashSet<String>();
      while (rows.next()) {
        names.add(rows.getString(1));
      }
      assertEquals(
          java.util.Set.of("id", "author_id", "post_id", "kind_code", "state", "created_at"),
          names);
    }
  }
}
