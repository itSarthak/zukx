package com.zukx.features.engagement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.support.AuthorPublishingFixtures.Seed;
import com.zukx.support.EngagementWorld;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class BookmarksResourceTest {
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

  private String path(UUID post) {
    return "/me/bookmarks/" + post;
  }

  private JsonNode list(UUID account, String query) throws Exception {
    var response = world.call(account, "GET", "/me/bookmarks" + (query == null ? "" : query), null);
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

  private long saved(UUID reader, UUID post) throws Exception {
    return world.count(
        "SELECT count(*) FROM bookmarks WHERE author_id = ? AND post_id = ?", reader, post);
  }

  @Test
  void savingAndUnsavingAreIdempotent() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    for (int i = 0; i < 2; i++) {
      var response = world.call(reader, "PUT", path(post.postId()), null);
      assertEquals(200, response.statusCode());
      assertTrue(world.read(response).path("bookmarked").asBoolean());
    }
    assertEquals(1, saved(reader, post.postId()));
    for (int i = 0; i < 2; i++) {
      var response = world.call(reader, "DELETE", path(post.postId()), null);
      assertEquals(200, response.statusCode());
      assertFalse(world.read(response).path("bookmarked").asBoolean());
    }
    assertEquals(0, saved(reader, post.postId()));
  }

  @Test
  void savingAnUnavailablePostIs404ButRemovingIsAllowed() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    assertEquals(200, world.call(reader, "PUT", path(post.postId()), null).statusCode());
    setVisibility(post.authorId(), 2);

    assertEquals(404, world.call(world.reader(), "PUT", path(post.postId()), null).statusCode());
    assertEquals(404, world.call(reader, "PUT", path(post.postId()), null).statusCode());
    assertEquals(200, world.call(reader, "DELETE", path(post.postId()), null).statusCode());
    assertEquals(0, saved(reader, post.postId()));
    assertEquals(200, world.call(reader, "DELETE", path(UUID.randomUUID()), null).statusCode());
    assertEquals(404, world.call(reader, "PUT", path(UUID.randomUUID()), null).statusCode());
  }

  @Test
  void listsNewestFirstWithCountsOnTheFirstPageOnly() throws Exception {
    UUID reader = world.reader();
    var posts = new ArrayList<Seed>();
    for (int i = 0; i < 3; i++) {
      Seed post = world.post();
      posts.add(post);
      world.call(reader, "PUT", path(post.postId()), null);
    }
    JsonNode first = list(reader, "?limit=2");
    assertEquals(2, first.path("items").size());
    assertEquals(
        posts.get(2).postId().toString(), first.path("items").get(0).path("postId").asText());
    assertEquals(
        posts.get(1).postId().toString(), first.path("items").get(1).path("postId").asText());
    assertEquals(3, first.path("counts").path("all").asInt());
    assertEquals(3, first.path("counts").path("available").asInt());
    assertEquals(0, first.path("counts").path("unavailable").asInt());

    JsonNode second = list(reader, "?limit=2&cursor=" + first.path("nextCursor").asText());
    assertEquals(1, second.path("items").size());
    assertEquals(
        posts.get(0).postId().toString(), second.path("items").get(0).path("postId").asText());
    assertFalse(second.has("counts"), "Counts are only sent with the first page");
    assertTrue(second.path("nextCursor").isNull());
    assertEquals(
        422,
        world
            .call(
                world.reader(),
                "GET",
                "/me/bookmarks?cursor=" + first.path("nextCursor").asText(),
                null)
            .statusCode(),
        "A cursor is bound to its account");
  }

  @Test
  void availableItemsCarryTheArticleDetails() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    world.call(reader, "PUT", path(post.postId()), null);
    JsonNode item = list(reader, null).path("items").get(0);
    assertTrue(item.path("available").asBoolean());
    assertEquals("Fixture post", item.path("title").asText());
    assertEquals("Fixture", item.path("authorName").asText());
    assertEquals("/@" + post.handle() + "/" + post.slug(), item.path("url").asText());
    assertEquals("Fixture excerpt", item.path("summary").asText());
    assertFalse(item.path("savedAt").asText().isEmpty());
    assertFalse(item.toString().contains("@example.test"));
  }

  @Test
  void unavailableItemsAreRedactedAndReturnWhenPublicAgain() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    world.call(reader, "PUT", path(post.postId()), null);
    setVisibility(post.authorId(), 2);

    JsonNode hidden = list(reader, null);
    JsonNode item = hidden.path("items").get(0);
    assertFalse(item.path("available").asBoolean());
    Set<String> fields = new TreeSet<>();
    item.fieldNames().forEachRemaining(fields::add);
    assertEquals(Set.of("available", "postId", "savedAt"), fields);
    assertEquals(1, hidden.path("counts").path("unavailable").asInt());
    assertEquals(0, hidden.path("counts").path("available").asInt());

    setVisibility(post.authorId(), 1);
    JsonNode back = list(reader, null).path("items").get(0);
    assertTrue(back.path("available").asBoolean());
    assertEquals("Fixture post", back.path("title").asText());
  }

  @Test
  void filtersByAvailability() throws Exception {
    UUID reader = world.reader();
    Seed open = world.post();
    Seed hidden = world.post();
    world.call(reader, "PUT", path(open.postId()), null);
    world.call(reader, "PUT", path(hidden.postId()), null);
    setVisibility(hidden.authorId(), 2);

    List<String> all = ids(list(reader, "?filter=all"));
    assertEquals(2, all.size());
    assertEquals(List.of(open.postId().toString()), ids(list(reader, "?filter=available")));
    assertEquals(List.of(hidden.postId().toString()), ids(list(reader, "?filter=unavailable")));
    JsonNode counts = list(reader, "?filter=available").path("counts");
    assertEquals(2, counts.path("all").asInt(), "Counts describe every tab, not the filter");
    assertEquals(1, counts.path("available").asInt());
    assertEquals(1, counts.path("unavailable").asInt());
    assertEquals(422, world.call(reader, "GET", "/me/bookmarks?filter=bogus", null).statusCode());
  }

  private List<String> ids(JsonNode page) {
    var ids = new ArrayList<String>();
    page.path("items").forEach(item -> ids.add(item.path("postId").asText()));
    return ids;
  }

  @Test
  void bookmarksArePrivateToTheirOwner() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    UUID other = world.reader();
    world.call(reader, "PUT", path(post.postId()), null);

    assertEquals(0, list(other, null).path("items").size());
    assertEquals(
        0,
        list(other, "?authorId=" + reader + "&accountId=" + reader).path("items").size(),
        "A caller cannot ask for someone else's list");
    assertEquals(
        401, world.call(null, "GET", "/me/bookmarks", null).statusCode(), "A session is required");
    assertEquals(401, world.call(null, "PUT", path(post.postId()), null).statusCode());

    JsonNode engagement =
        world.read(world.call(other, "GET", "/posts/" + post.postId() + "/engagement", null));
    assertFalse(engagement.path("viewer").path("bookmarked").asBoolean());
    JsonNode guest =
        world.read(world.call(null, "GET", "/posts/" + post.postId() + "/engagement", null));
    assertFalse(
        guest.toString().toLowerCase().contains("bookmark"), "No save count or flag is public");
    assertFalse(engagement.has("bookmarkCount"));
    assertEquals(
        0, saved(other, post.postId()), "Someone else's save never shows up as the viewer's own");
  }

  @Test
  void limitsBookmarkWritesToSixtyPerMinute() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    for (int i = 0; i < 60; i++) {
      assertEquals(200, world.call(reader, "PUT", path(post.postId()), null).statusCode());
    }
    var limited = world.call(reader, "PUT", path(post.postId()), null);
    assertEquals(429, limited.statusCode());
    assertTrue(limited.headers().firstValue("Retry-After").isPresent());
  }
}
