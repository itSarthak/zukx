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
class McpReadToolsTest {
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

  private McpClient connect(UUID author) throws Exception {
    var client = new McpClient(base, AgentTokens.create(world, author).value());
    client.connect();
    return client;
  }

  private static String postId(UUID post) {
    return "{\"post_id\":\"" + post + "\"}";
  }

  private UUID draft(UUID author) throws Exception {
    UUID id = UUID.randomUUID();
    var response = world.call(author, "POST", "/me/posts", "{\"id\":\"" + id + "\"}");
    assertEquals(200, response.statusCode(), response.body());
    return id;
  }

  /** Saves through the editor's route, so the stored blocks are ones the product accepts. */
  private long change(UUID author, String method, String path, long revision, String body)
      throws Exception {
    var request =
        EngagementApi.request(base, key, author, path)
            .header("Content-Type", "application/json")
            .header("If-Match", "\"revision-" + revision + "\"")
            .method(method, BodyPublishers.ofString(body))
            .build();
    var response = world.http.send(request, BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), response.body());
    return world.read(response).path("revision").asLong();
  }

  private long save(UUID author, UUID post, long revision, String blocks, String metadata)
      throws Exception {
    return change(
        author,
        "PUT",
        "/me/posts/" + post + "/draft",
        revision,
        "{\"contentFormatVersion\":1,\"blocks\":%s%s}".formatted(blocks, metadata));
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

  @Test
  void offersTheReadingToolsAsReadOnlyWithFlatInputs() throws Exception {
    var client = connect(world.reader());
    var tools = client.request("tools/list", "{}").path("result").path("tools");
    var names = new ArrayList<String>();
    for (JsonNode tool : tools) {
      String name = tool.path("name").asText();
      assertTrue(tool.path("description").asText().length() > 40, name);
      if (!tool.path("annotations").path("readOnlyHint").asBoolean()) {
        continue;
      }
      names.add(name);
      assertFalse(tool.path("annotations").path("destructiveHint").asBoolean(), name);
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
    }
    assertEquals(
        List.of("check_publish", "get_post", "get_profile", "list_posts"),
        names.stream().sorted().toList());
    for (JsonNode tool : tools) {
      if (tool.path("name").asText().equals("get_post")) {
        assertEquals("[\"post_id\"]", tool.path("inputSchema").path("required").toString());
      }
    }
  }

  @Test
  void getProfileDescribesTheAuthorAndTheTokenWithoutPrivateDetails() throws Exception {
    UUID author = world.reader();
    var client = new McpClient(base, AgentTokens.create(world, author, "posts:write").value());
    client.connect();
    var profile = client.ok("get_profile", "{}");
    String handle = profile.path("handle").asText();
    assertEquals("author-" + author.toString().substring(0, 18), handle);
    assertEquals("Fixture", profile.path("displayName").asText());
    assertTrue(profile.path("setupComplete").asBoolean());
    assertEquals("public", profile.path("accountVisibility").asText());
    assertEquals("[\"posts:read\",\"posts:write\"]", profile.path("tokenScopes").toString());
    assertFalse(profile.toString().contains("@example.test"));
    assertFalse(profile.toString().contains(author.toString()));
  }

  @Test
  void anUnfinishedAccountIsToldToFinishSetup() throws Exception {
    UUID author = world.reader();
    var client = connect(author);
    sql("UPDATE authors SET handle = NULL, sample_completed = false WHERE id = ?", author);
    assertFalse(client.ok("get_profile", "{}").path("setupComplete").asBoolean());
    assertEquals("Finish setup in the ZUKX app first", client.error("list_posts", "{}"));
    assertEquals(
        "Finish setup in the ZUKX app first", client.error("get_post", postId(UUID.randomUUID())));
  }

  @Test
  void listsOwnPostsWithTheirStateAndPublicAddress() throws Exception {
    var published = world.post();
    UUID author = published.authorId();
    UUID draft = draft(author);
    world.post();

    var posts = connect(author).ok("list_posts", "{}");
    assertTrue(posts.path("nextCursor").isNull());
    assertEquals(2, posts.path("posts").size(), posts.toString());
    var first = posts.path("posts").get(0);
    assertEquals(draft.toString(), first.path("id").asText());
    assertEquals("draft", first.path("status").asText());
    assertEquals(1, first.path("revision").asLong());
    assertFalse(first.path("hasUnpublishedChanges").asBoolean());
    assertTrue(first.path("publicUrl").isNull());
    assertTrue(first.path("updatedAt").asText().startsWith("20"));
    var second = posts.path("posts").get(1);
    assertEquals(published.postId().toString(), second.path("id").asText());
    assertEquals("Fixture post", second.path("title").asText());
    assertEquals("published", second.path("status").asText());
    assertEquals(published.slug(), second.path("slug").asText());
    assertEquals(
        origin + "/@" + published.handle() + "/" + published.slug(),
        second.path("publicUrl").asText());
  }

  @Test
  void listsPostsAPageAtATime() throws Exception {
    UUID author = world.reader();
    for (int i = 0; i < 51; i++) {
      draft(author);
    }
    var client = connect(author);
    var first = client.ok("list_posts", "{}");
    assertEquals(50, first.path("posts").size());
    String cursor = first.path("nextCursor").asText();
    var second = client.ok("list_posts", "{\"cursor\":\"" + cursor + "\"}");
    assertEquals(1, second.path("posts").size());
    assertTrue(second.path("nextCursor").isNull());
    assertEquals(50, client.ok("list_posts", "{\"cursor\":\"\"}").path("posts").size());
    assertTrue(client.error("list_posts", "{\"cursor\":\"nonsense\"}").startsWith("cursor:"));
  }

  @Test
  void getPostReturnsEveryBlockTypeInOrderWithItsSettings() throws Exception {
    UUID author = world.reader();
    UUID post = draft(author);
    UUID asset = UUID.randomUUID();
    sql(
        "INSERT INTO assets (id, owner_author_id, storage_key, mime_type, size_bytes)"
            + " VALUES (?, ?, ?, 'image/png', 1)",
        asset,
        author,
        "fixtures/" + asset);
    String blocks =
        """
        [{"id":"a","type":"text","text":"A bold start","richText":"A <strong>bold</strong> start",
          "alignment":"center","dropCap":true},
         {"id":"b","type":"heading","text":"Heading"},
         {"id":"c","type":"subheading","text":"Sub"},
         {"id":"d","type":"subtitle","text":"Subtitle"},
         {"id":"e","type":"kicker","text":"Kicker"},
         {"id":"f","type":"block-quote","text":"Quote"},
         {"id":"g","type":"pull-quote","text":"Pull","alignment":"right"},
         {"id":"h","type":"bulleted-list","text":"Bullet"},
         {"id":"i","type":"numbered-list","text":"1. Number"},
         {"id":"j","type":"code","text":"a*b <c>"},
         {"id":"k","type":"private-note","text":"note to self"},
         {"id":"l","type":"tk-reminder","text":"TK figures"},
         {"id":"m","type":"table","rows":[["a","b"],["1","2"]]},
         {"id":"n","type":"divider"},
         {"id":"o","type":"image","assetId":"%s","alt":"A chart","decorative":false},
         {"id":"p","type":"url-embed","url":"https://example.com/v"},
         {"id":"q","type":"html-embed","html":"<style>p{}</style><p>x</p>","scripts":true,
          "height":300},
         {"id":"r","type":"html-embed","html":""}]
        """
            .formatted(asset);
    long revision =
        save(
            author,
            post,
            1,
            blocks,
            ",\"title\":\"Title\",\"description\":\"About\",\"tagLabels\":[\"One\"],"
                + "\"canonicalUrlOverride\":\"https://example.com/a\",\"readerThemeCode\":3,"
                + "\"wide\":true,\"thumbnailAssetId\":\""
                + asset
                + "\"");

    var found = connect(author).ok("get_post", postId(post));
    assertEquals(post.toString(), found.path("id").asText());
    assertEquals(revision, found.path("revision").asLong());
    assertEquals("draft", found.path("status").asText());
    assertFalse(found.path("hasUnpublishedChanges").asBoolean());
    assertEquals(
        json.readTree(
            """
            {"title":"Title","description":"About","tags":["One"],
             "canonicalUrl":"https://example.com/a","theme":"blue","width":"wide",
             "coverAssetId":"%s"}"""
                .formatted(asset)),
        found.path("settings"));
    assertEquals(
        json.readTree(
            """
            [{"id":"a","type":"text","markdown":"A **bold** start","alignment":"center",
              "dropCap":true},
             {"id":"b","type":"heading","markdown":"Heading"},
             {"id":"c","type":"subheading","markdown":"Sub"},
             {"id":"d","type":"subtitle","markdown":"Subtitle"},
             {"id":"e","type":"kicker","markdown":"Kicker"},
             {"id":"f","type":"block-quote","markdown":"Quote"},
             {"id":"g","type":"pull-quote","markdown":"Pull","alignment":"right"},
             {"id":"h","type":"bulleted-list","markdown":"Bullet"},
             {"id":"i","type":"numbered-list","markdown":"1\\\\. Number"},
             {"id":"j","type":"code","text":"a*b <c>"},
             {"id":"k","type":"private-note","markdown":"note to self","shownToReaders":false},
             {"id":"l","type":"tk-reminder","markdown":"TK figures","shownToReaders":false},
             {"id":"m","type":"table","rows":[["a","b"],["1","2"]]},
             {"id":"n","type":"divider"},
             {"id":"o","type":"image","assetId":"%s","alt":"A chart","decorative":false},
             {"id":"p","type":"url-embed","url":"https://example.com/v"},
             {"id":"q","type":"html-embed","html":"<style>p{}</style><p>x</p>",
              "scriptsEnabled":true,"height":300},
             {"id":"r","type":"html-embed","html":"","scriptsEnabled":false}]
            """
                .formatted(asset)),
        found.path("blocks"));
  }

  @Test
  void showsWhenReadersSeeAnOlderVersion() throws Exception {
    UUID author = world.reader();
    UUID post = draft(author);
    String metadata = ",\"title\":\"Live\",\"description\":\"About\"";
    long revision =
        save(author, post, 1, "[{\"id\":\"a\",\"type\":\"text\",\"text\":\"one\"}]", metadata);
    revision = change(author, "PUT", "/me/posts/" + post + "/publication", revision, "{}");
    var client = connect(author);
    var published = client.ok("get_post", postId(post));
    assertEquals("published", published.path("status").asText());
    assertFalse(published.path("hasUnpublishedChanges").asBoolean());
    assertEquals("live", published.path("slug").asText());
    assertTrue(published.path("publicUrl").asText().endsWith("/live"));
    assertEquals("monochrome", published.path("settings").path("theme").asText());
    assertEquals("normal", published.path("settings").path("width").asText());

    save(author, post, revision, "[{\"id\":\"a\",\"type\":\"text\",\"text\":\"two\"}]", metadata);
    var edited = client.ok("get_post", postId(post));
    assertTrue(edited.path("hasUnpublishedChanges").asBoolean());
    assertEquals("two", edited.path("blocks").get(0).path("markdown").asText());
    assertTrue(
        client
            .ok("list_posts", "{}")
            .path("posts")
            .get(0)
            .path("hasUnpublishedChanges")
            .asBoolean());
  }

  @Test
  void anotherAuthorsPostLooksExactlyLikeAMissingOne() throws Exception {
    var other = world.post();
    var client = connect(world.reader());
    var theirs = client.call("get_post", postId(other.postId()));
    var missing = client.call("get_post", postId(UUID.randomUUID()));
    assertEquals(missing, theirs);
    assertTrue(theirs.path("isError").asBoolean());
    assertEquals("Post not found", McpClient.text(theirs));
    assertTrue(client.error("get_post", "{\"post_id\":\"1\"}").startsWith("post_id:"));
    assertTrue(client.call("get_post", "{}").path("isError").asBoolean());
  }

  @Test
  void aToolRefusesATokenWithoutItsScope() throws Exception {
    UUID author = world.reader();
    var token = AgentTokens.create(world, author);
    var client = new McpClient(base, token.value());
    client.connect();
    // No screen can create such a token; this stands in for a tool that needs a missing scope.
    sql("UPDATE access_tokens SET scopes = ARRAY['posts:write'] WHERE id = ?", token.id());
    assertEquals(
        "This token does not have posts:read. Create a token with that permission in ZUKX Settings.",
        client.error("list_posts", "{}"));
  }

  @Test
  void limitsReadsPerAccountAcrossItsTokens() throws Exception {
    UUID author = world.reader();
    var first = connect(author);
    var second = connect(author);
    for (int i = 0; i < 60; i++) {
      first.ok("get_profile", "{}");
      second.ok("get_profile", "{}");
    }
    String refused = second.error("get_profile", "{}");
    assertTrue(refused.matches("Too many requests.*Try again in \\d+ seconds\\."), refused);
    assertTrue(first.error("list_posts", "{}").startsWith("Too many requests"));
    connect(world.reader()).ok("get_profile", "{}");
  }

  @Test
  void logsEachCallWithoutTheTokenOrAnyContent() throws Exception {
    var post = world.post();
    var token = AgentTokens.create(world, post.authorId());
    var client = new McpClient(base, token.value());
    client.connect();
    var lines = new CopyOnWriteArrayList<String>();
    var handler =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            lines.add(record.getMessage() + " " + record.getThrown());
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    var logger = Logger.getLogger("com.zukx.features.mcp");
    logger.addHandler(handler);
    try {
      client.ok("get_post", postId(post.postId()));
      client.error("get_post", postId(UUID.randomUUID()));
    } finally {
      logger.removeHandler(handler);
    }
    String prefix =
        "operation=mcp_tool tool=get_post tokenId=%s accountId=%s outcome="
            .formatted(token.id(), post.authorId());
    assertEquals(List.of(prefix + "ok null", prefix + "NOT_FOUND null"), lines);
    String all = lines.toString();
    for (String secret :
        List.of(token.value(), "Fixture excerpt", "Fixture post", post.postId().toString())) {
      assertFalse(all.contains(secret), secret);
    }
  }
}
