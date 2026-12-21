package com.zukx.features.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.support.AgentTokens;
import com.zukx.support.EngagementApi;
import com.zukx.support.EngagementWorld;
import com.zukx.support.McpClient;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class McpPublishToolsTest {
  private static final String STALE =
      "The post changed; call get_post again and retry with the new revision";
  private static final String FIXED_URL =
      "The URL of a published article cannot be changed through the agent";
  private static final String TEXT = "[{\"id\":\"a\",\"type\":\"text\",\"text\":\"%s\"}]";

  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @TestHTTPResource URI base;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  @ConfigProperty(name = "zukx.public.origin")
  String origin;

  EngagementWorld world;

  @BeforeEach
  void world() {
    world = new EngagementWorld(database, json, base, key);
  }

  private McpClient connect(UUID author, String... scopes) throws Exception {
    var client = new McpClient(base, AgentTokens.create(world, author, scopes).value());
    client.connect();
    return client;
  }

  private McpClient publisher(UUID author) throws Exception {
    return connect(author, "posts:publish");
  }

  private static String args(UUID post) {
    return "{\"post_id\":\"" + post + "\"}";
  }

  private static String args(UUID post, long revision) {
    return "{\"post_id\":\"%s\",\"revision\":%d}".formatted(post, revision);
  }

  private static String args(UUID post, long revision, String slug) {
    return "{\"post_id\":\"%s\",\"revision\":%d,\"slug\":\"%s\"}".formatted(post, revision, slug);
  }

  private static String wall(UUID post, long revision, int position) {
    return "{\"post_id\":\"%s\",\"revision\":%d,\"position\":%d}"
        .formatted(post, revision, position);
  }

  private UUID empty(UUID author) throws Exception {
    UUID id = UUID.randomUUID();
    var response = world.call(author, "POST", "/me/posts", "{\"id\":\"" + id + "\"}");
    assertEquals(200, response.statusCode(), response.body());
    return id;
  }

  /** A draft ready to publish, saved through the editor's route. Its revision is 2. */
  private UUID ready(UUID author, String title) throws Exception {
    UUID post = empty(author);
    assertEquals(2, save(author, post, 1, title, "one"));
    return post;
  }

  private long save(UUID author, UUID post, long revision, String title, String text)
      throws Exception {
    var request =
        EngagementApi.request(base, key, author, "/me/posts/" + post + "/draft")
            .header("Content-Type", "application/json")
            .header("If-Match", "\"revision-" + revision + "\"")
            .PUT(
                BodyPublishers.ofString(
                    ("{\"contentFormatVersion\":1,\"blocks\":%s,\"title\":\"%s\","
                            + "\"description\":\"About\"}")
                        .formatted(TEXT.formatted(text), title)))
            .build();
    var response = world.http.send(request, BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), response.body());
    return world.read(response).path("revision").asLong();
  }

  /** What a guest reading the article gets. */
  private JsonNode read(String handle, String slug) throws Exception {
    var response =
        world.http.send(
            EngagementApi.get(base, key, null, "/reader/authors/" + handle + "/posts/" + slug),
            BodyHandlers.ofString());
    return world.read(response);
  }

  private static String handle(UUID author) {
    return "author-" + author.toString().substring(0, 18);
  }

  private String url(UUID author, String slug) {
    return origin + "/@" + handle(author) + "/" + slug;
  }

  private long published(UUID post) throws SQLException {
    return world.count("SELECT count(*) FROM publications WHERE post_id = ?", post);
  }

  private long revision(UUID post) throws SQLException {
    return world.count("SELECT revision FROM posts WHERE id = ?", post);
  }

  private void sql(String sql, Object... inputs) throws SQLException {
    try (var connection = database.getConnection();
        var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < inputs.length; i++) {
        statement.setObject(i + 1, inputs[i]);
      }
      statement.executeUpdate();
    }
  }

  private static List<String> strings(JsonNode array) {
    var values = new ArrayList<String>();
    array.forEach(value -> values.add(value.asText()));
    return values;
  }

  @Test
  void offersPublishingToolsThatSayWhatTheyDoToReaders() throws Exception {
    var client = publisher(world.reader());
    var tools = client.request("tools/list", "{}").path("result").path("tools");
    var found = new ArrayList<String>();
    for (JsonNode tool : tools) {
      String name = tool.path("name").asText();
      if (!List.of("check_publish", "publish_post", "unpublish_post", "feature_post")
          .contains(name)) {
        continue;
      }
      found.add(name);
      var schema = tool.path("inputSchema");
      assertFalse(schema.toString().matches("(?s).*(\\$ref|oneOf|anyOf|allOf).*"), name);
      for (JsonNode property : schema.path("properties")) {
        assertTrue(
            List.of("string", "integer", "boolean").contains(property.path("type").asText()), name);
      }
      schema
          .path("properties")
          .fieldNames()
          .forEachRemaining(field -> assertFalse(field.matches("(?i).*(author|account).*"), field));
      assertEquals(
          name.equals("check_publish"),
          tool.path("annotations").path("readOnlyHint").asBoolean(),
          name);
      if (name.equals("publish_post")) {
        String description = tool.path("description").asText();
        for (String said : List.of("public", "check_publish", "confirm", "archive", "delete")) {
          assertTrue(description.contains(said), said);
        }
        assertEquals("[\"post_id\",\"revision\"]", schema.path("required").toString());
      }
    }
    assertEquals(4, found.size(), found.toString());
  }

  @Test
  void onlyATokenWithPublishPermissionChangesWhatReadersSee() throws Exception {
    UUID author = world.reader();
    UUID draft = ready(author, "Draft");
    UUID live = ready(author, "Live");
    publisher(author).ok("publish_post", args(live, 2));

    var writer = connect(author, "posts:write");
    String refused =
        "This token does not have posts:publish. Create a token with that permission in ZUKX"
            + " Settings.";
    assertEquals(refused, writer.error("publish_post", args(draft, 2)));
    assertEquals(refused, writer.error("unpublish_post", args(live, 3)));
    assertEquals(refused, writer.error("feature_post", wall(live, 3, 1)));
    assertEquals(0, published(draft));
    assertEquals(1, published(live));
    assertEquals(3, revision(live));

    assertTrue(connect(author).ok("check_publish", args(draft)).path("canPublish").asBoolean());
  }

  @Test
  void checkPublishNamesWhatStandsInTheWayAndChangesNothing() throws Exception {
    UUID author = world.reader();
    UUID post = empty(author);
    var client = connect(author);

    var check = client.ok("check_publish", args(post));
    assertFalse(check.path("canPublish").asBoolean());
    assertEquals(
        List.of(
            "blocks: Add reader content before publishing.",
            "description: Add a description before publishing.",
            "title: Add a title before publishing."),
        strings(check.path("problems")));
    assertEquals("untitled-post", check.path("slug").asText());
    assertEquals(1, check.path("revision").asLong());
    assertEquals(1, revision(post));
    assertEquals(0, published(post));
    assertEquals(0, world.count("SELECT count(*) FROM post_slug_claims WHERE post_id = ?", post));

    sql("UPDATE posts SET lifecycle_state_code = 2 WHERE id = ?", post);
    var archived = client.ok("check_publish", args(post));
    assertEquals("archived", archived.path("status").asText());
    assertTrue(
        strings(archived.path("problems")).stream().anyMatch(p -> p.startsWith("status:")),
        archived.toString());
    assertTrue(publisher(author).error("publish_post", args(post, 1)).contains("archived"));
  }

  @Test
  void checkPublishSaysWhereTheArticleWillBeAndWhoWillSeeIt() throws Exception {
    UUID author = world.reader();
    UUID post = ready(author, "My Big News");
    var client = publisher(author);

    var first = client.ok("check_publish", args(post));
    assertTrue(first.path("canPublish").asBoolean());
    assertEquals(0, first.path("problems").size());
    assertEquals("draft", first.path("status").asText());
    assertEquals("My Big News", first.path("title").asText());
    assertEquals("About", first.path("description").asText());
    assertTrue(first.path("firstPublish").asBoolean());
    assertEquals("my-big-news", first.path("slug").asText());
    assertEquals(url(author, "my-big-news"), first.path("publicUrl").asText());
    assertEquals("public", first.path("accountVisibility").asText());
    assertTrue(first.path("readers").asText().startsWith("Anyone"), first.toString());

    var done = client.ok("publish_post", args(post, 2));
    save(author, post, done.path("revision").asLong(), "Renamed", "two");
    var again = client.ok("check_publish", args(post));
    assertFalse(again.path("firstPublish").asBoolean());
    assertTrue(again.path("hasUnpublishedChanges").asBoolean());
    assertEquals("published", again.path("status").asText());
    assertEquals("my-big-news", again.path("slug").asText());

    world.setVisibility(author, 2);
    var hidden = client.ok("check_publish", args(post));
    assertEquals("private", hidden.path("accountVisibility").asText());
    assertTrue(hidden.path("publicUrl").isNull());
    assertTrue(hidden.path("readers").asText().contains("private"), hidden.toString());
  }

  @Test
  void publishesTheReviewedRevisionAtTheChosenAddress() throws Exception {
    UUID author = world.reader();
    UUID post = ready(author, "Title");
    var client = publisher(author);

    var done = client.ok("publish_post", args(post, 2, "my-address"));
    assertEquals(post.toString(), done.path("postId").asText());
    assertEquals(3, done.path("revision").asLong());
    assertEquals("published", done.path("status").asText());
    assertEquals("my-address", done.path("slug").asText());
    assertEquals(url(author, "my-address"), done.path("publicUrl").asText());
    assertTrue(done.path("firstPublish").asBoolean());
    assertEquals("public", done.path("accountVisibility").asText());
    assertEquals("Title", read(handle(author), "my-address").path("title").asText());
  }

  @Test
  void refusesToPublishARevisionThatIsNoLongerCurrent() throws Exception {
    UUID author = world.reader();
    UUID post = ready(author, "Title");
    var client = publisher(author);
    save(author, post, 2, "Title", "changed after the review");

    assertEquals(STALE, client.error("publish_post", args(post, 2)));
    assertEquals(0, published(post));
    assertEquals(3, revision(post));
  }

  @Test
  void refusalsToPublishSayWhatToFix() throws Exception {
    UUID author = world.reader();
    UUID taken = ready(author, "Taken");
    UUID post = empty(author);
    var client = publisher(author);
    client.ok("publish_post", args(taken, 2, "taken"));

    assertEquals(
        "blocks: Add reader content before publishing."
            + " description: Add a description before publishing."
            + " title: Add a title before publishing.",
        client.error("publish_post", args(post, 1)));
    save(author, post, 1, "Title", "words");
    assertTrue(client.error("publish_post", args(post, 2, "Not A Slug")).startsWith("slug:"));
    assertTrue(client.error("publish_post", args(post, 2, "a".repeat(121))).startsWith("slug:"));
    String clash = client.error("publish_post", args(post, 2, "taken"));
    assertTrue(clash.startsWith("slug: another of your posts"), clash);
    assertEquals(0, published(post));
    assertEquals(2, revision(post));
    assertTrue(
        client.error("publish_post", "{\"post_id\":\"1\",\"revision\":1}").startsWith("post_id:"));

    sql("UPDATE authors SET handle = NULL, sample_completed = false WHERE id = ?", author);
    assertEquals("Finish setup in the ZUKX app first", client.error("publish_post", args(post, 2)));
  }

  @Test
  void republishingPublishesTheChangesWithoutMovingTheArticle() throws Exception {
    UUID author = world.reader();
    UUID post = ready(author, "Original");
    var client = publisher(author);
    client.ok("publish_post", args(post, 2));
    save(author, post, 3, "Renamed", "two");

    assertEquals(FIXED_URL, client.error("publish_post", args(post, 4, "renamed")));
    assertEquals("Original", read(handle(author), "original").path("title").asText());

    var done = client.ok("publish_post", args(post, 4));
    assertFalse(done.path("firstPublish").asBoolean());
    assertEquals("original", done.path("slug").asText());
    assertEquals("Renamed", read(handle(author), "original").path("title").asText());
    // Naming the current address, or an empty one, is not a change of address.
    var same = client.ok("publish_post", args(post, 5, "original"));
    assertEquals("original", same.path("slug").asText());
    assertEquals("original", client.ok("publish_post", args(post, 6, "")).path("slug").asText());

    client.ok("unpublish_post", args(post, 7));
    assertEquals(FIXED_URL, client.error("publish_post", args(post, 8, "elsewhere")));
    assertEquals("original", client.ok("publish_post", args(post, 8)).path("slug").asText());
  }

  @Test
  void unpublishTakesTheArticleDownAndKeepsTheDraft() throws Exception {
    UUID author = world.reader();
    UUID post = ready(author, "Title");
    var client = publisher(author);
    client.ok("publish_post", args(post, 2));
    client.ok("feature_post", wall(post, 3, 1));

    assertEquals(STALE, client.error("unpublish_post", args(post, 3)));
    assertEquals(1, published(post));

    var done = client.ok("unpublish_post", args(post, 4));
    assertEquals("draft", done.path("status").asText());
    assertEquals(5, done.path("revision").asLong());
    assertEquals("title", done.path("slug").asText());
    assertTrue(done.path("publicUrl").isNull());
    assertEquals("missing", read(handle(author), "title").path("state").asText());
    var kept = client.ok("get_post", args(post));
    assertEquals("one", kept.path("blocks").get(0).path("markdown").asText());
    assertTrue(kept.path("featuredPosition").isNull());

    assertTrue(client.error("unpublish_post", args(post, 5)).contains("not published"));
    assertEquals(5, revision(post));
  }

  @Test
  void featuresArticlesOnTheWallWithoutSilentlyDisplacingAny() throws Exception {
    UUID author = world.reader();
    UUID first = ready(author, "First");
    UUID second = ready(author, "Second");
    UUID draft = ready(author, "Draft");
    var client = publisher(author);
    client.ok("publish_post", args(first, 2));
    client.ok("publish_post", args(second, 2));

    assertTrue(client.error("feature_post", wall(draft, 2, 1)).contains("Publish"));
    assertTrue(client.error("feature_post", wall(first, 3, 4)).startsWith("position:"));
    assertTrue(client.error("feature_post", wall(first, 3, -1)).startsWith("position:"));
    assertEquals(STALE, client.error("feature_post", wall(first, 2, 1)));

    var placed = client.ok("feature_post", wall(first, 3, 1));
    assertEquals(1, placed.path("featuredPosition").asInt());
    assertEquals(4, placed.path("revision").asLong());
    assertEquals("published", placed.path("status").asText());
    assertEquals(url(author, "first"), placed.path("publicUrl").asText());
    assertTrue(placed.path("removedFromWall").isNull());

    String occupied = client.error("feature_post", wall(second, 3, 1));
    assertTrue(occupied.contains("replace_post_id=" + first), occupied);
    assertEquals(3, revision(second));

    String replace =
        "{\"post_id\":\"%s\",\"revision\":3,\"position\":%d,\"replace_post_id\":\"%s\"}";
    assertTrue(
        client
            .error("feature_post", replace.formatted(second, 2, first))
            .startsWith("replace_post_id:"));
    var replaced = client.ok("feature_post", replace.formatted(second, 1, first));
    assertEquals(1, replaced.path("featuredPosition").asInt());
    assertEquals(first.toString(), replaced.path("removedFromWall").asText());
    assertEquals(
        0,
        world.count(
            "SELECT count(*) FROM posts WHERE id = ? AND featured_position IS NOT NULL", first));

    var removed = client.ok("feature_post", wall(second, 4, 0));
    assertTrue(removed.path("featuredPosition").isNull());
    assertEquals(5, removed.path("revision").asLong());
    client.ok("feature_post", wall(second, 5, 3));
    var omitted = client.ok("feature_post", args(second, 6));
    assertTrue(omitted.path("featuredPosition").isNull());
    assertEquals(7, omitted.path("revision").asLong());
  }

  @Test
  void anotherAuthorsPostLooksExactlyLikeAMissingOne() throws Exception {
    var other = world.post();
    var client = publisher(world.reader());
    for (UUID post : List.of(other.postId(), UUID.randomUUID())) {
      assertEquals("Post not found", client.error("check_publish", args(post)));
      assertEquals("Post not found", client.error("publish_post", args(post, 1)));
      assertEquals("Post not found", client.error("unpublish_post", args(post, 1)));
      assertEquals("Post not found", client.error("feature_post", wall(post, 1, 1)));
    }
    assertEquals(1, published(other.postId()));
    assertEquals(1, revision(other.postId()));
  }

  @Test
  void allowsTenPublicationsAnHourAcrossAnAccountsTokens() throws Exception {
    UUID author = world.reader();
    UUID post = ready(author, "Title");
    var first = publisher(author);
    var second = publisher(author);
    // Refused attempts publish nothing, so they do not use up the hour.
    for (int i = 0; i < 12; i++) {
      first.error("publish_post", args(post, 1));
    }
    long revision = 2;
    for (int i = 0; i < 10; i++) {
      var client = i % 2 == 0 ? first : second;
      revision = client.ok("publish_post", args(post, revision)).path("revision").asLong();
    }
    String refused = second.error("publish_post", args(post, revision));
    assertTrue(refused.matches("Too many requests.*Try again in \\d+ seconds\\."), refused);
    assertEquals(revision, revision(post));
    // Taking an article down must never wait for the publishing limit.
    first.ok("unpublish_post", args(post, revision));

    UUID other = world.reader();
    publisher(other).ok("publish_post", args(ready(other, "Title"), 2));
  }

  @Test
  void logsPublishingWithoutContent() throws Exception {
    UUID author = world.reader();
    UUID post = ready(author, "Secret headline");
    var token = AgentTokens.create(world, author, "posts:publish");
    var client = new McpClient(base, token.value());
    client.connect();
    var lines = new CopyOnWriteArrayList<String>();
    var handler =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            lines.add(record.getMessage());
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    var logger = Logger.getLogger("com.zukx.features.mcp");
    logger.addHandler(handler);
    try {
      client.ok("publish_post", args(post, 2));
      client.error("publish_post", args(post, 3, "another"));
      client.ok("unpublish_post", args(post, 3));
    } finally {
      logger.removeHandler(handler);
    }
    String line = "operation=mcp_tool tool=%s tokenId=%s accountId=%s outcome=%s";
    assertEquals(
        List.of(
            line.formatted("publish_post", token.id(), author, "ok"),
            line.formatted("publish_post", token.id(), author, "URL_FIXED"),
            line.formatted("unpublish_post", token.id(), author, "ok")),
        lines);
  }
}
