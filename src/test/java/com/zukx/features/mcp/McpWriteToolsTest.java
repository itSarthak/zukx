package com.zukx.features.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class McpWriteToolsTest {
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @TestHTTPResource URI base;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  EngagementWorld world;
  UUID author;
  McpClient client;

  @BeforeEach
  void connect() throws Exception {
    world = new EngagementWorld(database, json, base, key);
    author = world.reader();
    client = connect(author, "posts:write");
  }

  private McpClient connect(UUID account, String... scopes) throws Exception {
    var connected = new McpClient(base, AgentTokens.create(world, account, scopes).value());
    connected.connect();
    return connected;
  }

  /** Tool arguments from name and value pairs; null values are left out. */
  private String args(Object... pairs) {
    var object = new LinkedHashMap<String, Object>();
    for (int i = 0; i < pairs.length; i += 2) {
      if (pairs[i + 1] != null) {
        object.put((String) pairs[i], pairs[i + 1]);
      }
    }
    try {
      return json.writeValueAsString(object);
    } catch (Exception invalid) {
      throw new AssertionError(invalid);
    }
  }

  private JsonNode create(Object... pairs) throws Exception {
    return client.ok("create_draft", args(pairs));
  }

  private JsonNode draft(String markdown) throws Exception {
    return create("client_request_id", UUID.randomUUID().toString(), "markdown", markdown);
  }

  private static UUID id(JsonNode written) {
    return UUID.fromString(written.path("postId").asText());
  }

  private static long revision(JsonNode written) {
    return written.path("revision").asLong();
  }

  private static String changed(JsonNode written, int index) {
    return written.path("changedBlockIds").path(index).asText();
  }

  private JsonNode stored(UUID post) throws Exception {
    var response = world.call(author, "GET", "/me/posts/" + post, null);
    assertEquals(200, response.statusCode(), response.body());
    return world.read(response);
  }

  private List<String> types(UUID post) throws Exception {
    var types = new ArrayList<String>();
    stored(post).path("blocks").forEach(block -> types.add(block.path("type").asText()));
    return types;
  }

  private JsonNode block(UUID post, String blockId) throws Exception {
    for (JsonNode block : stored(post).path("blocks")) {
      if (block.path("id").asText().equals(blockId)) {
        return block;
      }
    }
    throw new AssertionError("No block " + blockId);
  }

  /** Each block exactly as the database holds it. */
  private Map<String, String> rows(UUID post) throws SQLException {
    var rows = new LinkedHashMap<String, String>();
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement(
                "SELECT element->>'id', element::text FROM working_drafts,"
                    + " jsonb_array_elements(blocks) WITH ORDINALITY AS e(element, position)"
                    + " WHERE post_id = ? ORDER BY position")) {
      query.setObject(1, post);
      try (var row = query.executeQuery()) {
        while (row.next()) {
          rows.put(row.getString(1), row.getString(2));
        }
      }
    }
    return rows;
  }

  private UUID asset(UUID owner) throws SQLException {
    UUID id = UUID.randomUUID();
    try (var connection = database.getConnection();
        var insert =
            connection.prepareStatement(
                "INSERT INTO assets (id, owner_author_id, storage_key, mime_type, size_bytes)"
                    + " VALUES (?, ?, ?, 'image/png', 300)")) {
      insert.setObject(1, id);
      insert.setObject(2, owner);
      insert.setString(3, "fixture/" + id);
      insert.executeUpdate();
    }
    return id;
  }

  /** A draft with every block type and every field, saved the way the editor saves. */
  private UUID editorDraft() throws Exception {
    UUID post = UUID.randomUUID();
    assertEquals(
        200, world.call(author, "POST", "/me/posts", "{\"id\":\"" + post + "\"}").statusCode());
    UUID picture = asset(author);
    String blocks =
        """
        [{"id":"text","type":"text","text":"a b","richText":"a <b>b</b>","alignment":"right","dropCap":true},
         {"id":"heading","type":"heading","text":"Heading","alignment":"center"},
         {"id":"subheading","type":"subheading","text":"Sub"},
         {"id":"subtitle","type":"subtitle","text":"Subtitle"},
         {"id":"kicker","type":"kicker","text":"Kicker","richText":"<em>Kicker</em>"},
         {"id":"quote","type":"block-quote","text":"q"},
         {"id":"pull","type":"pull-quote","text":"p"},
         {"id":"bullet","type":"bulleted-list","text":"one"},
         {"id":"number","type":"numbered-list","text":"two"},
         {"id":"code","type":"code","text":"  x < y\\n"},
         {"id":"note","type":"private-note","text":"secret"},
         {"id":"tk","type":"tk-reminder","text":"TK"},
         {"id":"table","type":"table","rows":[["a","b"],["c",""]]},
         {"id":"divider","type":"divider"},
         {"id":"image","type":"image","assetId":"%s","alt":"Alt","decorative":false},
         {"id":"url","type":"url-embed","url":"https://example.com/v"},
         {"id":"html","type":"html-embed","html":"<p>a</p>","scripts":true,"height":400}]
        """
            .formatted(picture);
    var response =
        save(post, 1, "PUT", "{\"contentFormatVersion\":1,\"blocks\":%s}".formatted(blocks));
    assertEquals(200, response.statusCode(), response.body());
    return post;
  }

  private HttpResponse<String> save(UUID post, long revision, String method, String body)
      throws Exception {
    var request =
        EngagementApi.request(base, key, author, "/me/posts/" + post + "/draft")
            .header("Content-Type", "application/json")
            .header("If-Match", "\"revision-" + revision + "\"")
            .method(method, BodyPublishers.ofString(body))
            .build();
    return world.http.send(request, BodyHandlers.ofString());
  }

  private static final java.util.Set<String> PUBLISHING =
      java.util.Set.of("publish_post", "unpublish_post", "feature_post");

  @Test
  void offersTheWritingToolsWithFlatInputs() throws Exception {
    var tools = client.request("tools/list", "{}").path("result").path("tools");
    var writing = new LinkedHashMap<String, JsonNode>();
    for (JsonNode tool : tools) {
      if (!tool.path("annotations").path("readOnlyHint").asBoolean()
          && !PUBLISHING.contains(tool.path("name").asText())) {
        writing.put(tool.path("name").asText(), tool);
      }
    }
    assertEquals(
        List.of(
            "add_image_from_url",
            "create_draft",
            "create_image_upload",
            "delete_block",
            "insert_block",
            "insert_blocks",
            "move_block",
            "update_block",
            "update_post_settings"),
        writing.keySet().stream().sorted().toList());
    for (var tool : writing.values()) {
      var schema = tool.path("inputSchema");
      assertFalse(schema.toString().matches("(?s).*(\\$ref|oneOf|anyOf|allOf).*"));
      for (JsonNode property : schema.path("properties")) {
        String type = property.path("type").asText();
        assertTrue(
            List.of("string", "integer", "boolean", "array").contains(type), schema.toString());
        if (type.equals("array")) {
          assertEquals("string", property.path("items").path("type").asText());
        }
      }
      schema
          .path("properties")
          .fieldNames()
          .forEachRemaining(
              field -> {
                assertFalse(field.matches("(?i).*(author|account).*|scripts.*"), field);
              });
    }
    var insert = writing.get("insert_block").path("inputSchema");
    assertEquals(17, insert.path("properties").path("type").path("enum").size(), insert.toString());
    assertTrue(insert.toString().contains("tk-reminder"), insert.toString());
    assertEquals(
        "[\"start\",\"end\"]", insert.path("properties").path("position").path("enum").toString());
    assertEquals("[\"post_id\",\"revision\",\"type\"]", insert.path("required").toString());
    assertEquals(
        "[\"client_request_id\"]",
        writing.get("create_draft").path("inputSchema").path("required").toString());
    var settings = writing.get("update_post_settings").path("inputSchema").path("properties");
    assertEquals(
        "[\"green\",\"monochrome\",\"blue\"]", settings.path("theme").path("enum").toString());
    assertEquals("[\"wide\",\"normal\"]", settings.path("width").path("enum").toString());
  }

  @Test
  void createsADraftOnceForEachRequestId() throws Exception {
    String request = UUID.randomUUID().toString();
    var first = create("client_request_id", request, "title", "Hello", "markdown", "# A\n\nb");
    assertTrue(first.path("created").asBoolean());
    assertEquals(2, revision(first));
    assertEquals(2, first.path("changedBlockIds").size());
    assertEquals(List.of("heading", "text"), types(id(first)));
    assertEquals("Hello", stored(id(first)).path("title").asText());

    // A retry, even with other content, is the same post and changes nothing.
    var again = create("client_request_id", request, "title", "Other", "markdown", "other");
    assertFalse(again.path("created").asBoolean());
    assertEquals(id(first), id(again));
    assertEquals(2, revision(again));
    assertEquals(0, again.path("changedBlockIds").size());
    assertEquals("Hello", stored(id(first)).path("title").asText());
    assertEquals(1, client.ok("list_posts", "{}").path("posts").size());

    // The same id from another account is another post.
    var other =
        connect(world.reader(), "posts:write")
            .ok("create_draft", args("client_request_id", request));
    assertNotEquals(id(first), id(other));
    assertTrue(other.path("created").asBoolean());
  }

  @Test
  void concurrentRetriesMakeOnePostAndFillItOnce() throws Exception {
    String arguments = args("client_request_id", "parallel", "markdown", "once");
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var calls = new ArrayList<Future<JsonNode>>();
      for (int i = 0; i < 6; i++) {
        calls.add(pool.submit(() -> client.ok("create_draft", arguments)));
      }
      var posts = new HashSet<UUID>();
      int created = 0;
      for (var call : calls) {
        posts.add(id(call.get()));
        assertEquals(2, revision(call.get()));
        created += call.get().path("created").asBoolean() ? 1 : 0;
      }
      assertEquals(1, posts.size());
      assertEquals(1, created);
      assertEquals(List.of("text"), types(posts.iterator().next()));
    }
  }

  @Test
  void createsAnEmptyDraftLikeTheEditorsNewOne() throws Exception {
    var written = create("client_request_id", "empty");
    assertEquals(1, revision(written));
    assertEquals(List.of("text"), types(id(written)));
    assertEquals(block(id(written), changed(written, 0)).path("type").asText(), "text");
    var titled = create("client_request_id", "titled", "title", "Only a title");
    assertEquals(2, revision(titled));
    assertEquals(List.of("text"), types(id(titled)));
  }

  @Test
  void createsNothingWhenTheContentIsRefused() throws Exception {
    assertTrue(
        client
            .error("create_draft", args("client_request_id", "bad", "markdown", "### deep"))
            .contains("heading levels"));
    assertTrue(
        client
            .error(
                "create_draft",
                args(
                    "client_request_id",
                    "bad",
                    "markdown",
                    "![a](asset:" + asset(world.reader()) + ")"))
            .contains("asset"));
    assertTrue(
        client
            .error("create_draft", args("client_request_id", "bad", "title", "x".repeat(181)))
            .contains("title"));
    assertTrue(
        client.error("create_draft", args("client_request_id", " ")).contains("client_request_id"));
    assertEquals(0, client.ok("list_posts", "{}").path("posts").size());
    assertTrue(create("client_request_id", "bad").path("created").asBoolean());
  }

  @Test
  void anUnfinishedAccountCannotWrite() throws Exception {
    try (var connection = database.getConnection();
        var update =
            connection.prepareStatement(
                "UPDATE authors SET handle = NULL, sample_completed = false WHERE id = ?")) {
      update.setObject(1, author);
      update.executeUpdate();
    }
    assertEquals(
        "Finish setup in the ZUKX app first",
        client.error("create_draft", args("client_request_id", "x")));
  }

  @Test
  void insertsMarkdownAsBlocksWhereAsked() throws Exception {
    var draft = draft("first\n\nlast");
    UUID post = id(draft);
    String first = changed(draft, 0);

    var middle =
        client.ok(
            "insert_blocks",
            args(
                "post_id",
                post,
                "revision",
                revision(draft),
                "after_block_id",
                first,
                "markdown",
                "## two\n\n- three\n- four"));
    assertEquals(revision(draft) + 1, revision(middle));
    assertEquals(3, middle.path("changedBlockIds").size());
    var start =
        client.ok(
            "insert_blocks",
            args(
                "post_id",
                post,
                "revision",
                revision(middle),
                "position",
                "start",
                "markdown",
                "# zero"));
    client.ok(
        "insert_blocks",
        args("post_id", post, "revision", revision(start), "position", "end", "markdown", "---"));

    var texts = new ArrayList<String>();
    stored(post).path("blocks").forEach(block -> texts.add(block.path("text").asText("-")));
    assertEquals(List.of("zero", "first", "two", "three", "four", "last", "-"), texts);
    assertTrue(changed(middle, 0).matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"));
  }

  @Test
  void needsExactlyOnePlaceToInsertAt() throws Exception {
    var draft = draft("a");
    Object[] base = {"post_id", id(draft), "revision", revision(draft), "markdown", "b"};
    for (Object[] place :
        new Object[][] {
          {},
          {"position", "end", "after_block_id", changed(draft, 0)},
          {"after_block_id", "no-such-block"}
        }) {
      var all = new ArrayList<>(List.of(base));
      all.addAll(List.of(place));
      assertTrue(
          client.error("insert_blocks", args(all.toArray())).contains("after_block_id"),
          List.of(place).toString());
    }
    assertTrue(
        client
            .error(
                "insert_blocks",
                args(
                    "post_id",
                    id(draft),
                    "revision",
                    revision(draft),
                    "position",
                    "end",
                    "markdown",
                    " "))
            .contains("markdown"));
    assertEquals(revision(draft), stored(id(draft)).path("revision").asLong());
  }

  @Test
  void insertsOneBlockOfAnyType() throws Exception {
    var draft = draft("a");
    UUID post = id(draft);
    long revision = revision(draft);
    UUID picture = asset(author);
    Object[][] blocks = {
      {"type", "kicker", "markdown", "*k*"},
      {"type", "private-note", "markdown", "note"},
      {"type", "tk-reminder", "markdown", "TK"},
      {"type", "subtitle", "markdown", "s", "alignment", "center"},
      {"type", "pull-quote", "markdown", "q"},
      {"type", "text", "markdown", "lead", "drop_cap", true},
      {"type", "url-embed", "url", "https://example.com/v"},
      {"type", "html-embed", "html", "<p>x</p>", "height", 300},
      {"type", "image", "asset_id", picture, "alt", "A picture"},
      {"type", "table", "table_markdown", "|a|b|\n|-|-|\n|1|2|"},
      {"type", "divider"},
      {"type", "code", "markdown", "x = 1"}
    };
    for (Object[] spec : blocks) {
      var all = new ArrayList<Object>(List.of("post_id", post, "revision", revision));
      all.addAll(List.of("position", "end"));
      all.addAll(List.of(spec));
      var written = client.ok("insert_block", args(all.toArray()));
      revision = revision(written);
      assertEquals(spec[1], block(post, changed(written, 0)).path("type").asText());
    }
    assertEquals(1 + blocks.length, stored(post).path("blocks").size());
    var view = client.ok("get_post", args("post_id", post));
    assertEquals(revision, view.path("revision").asLong());
  }

  @Test
  void leavesEveryOtherBlockAndFieldByteForByte() throws Exception {
    UUID post = editorDraft();
    var before = rows(post);

    var updated =
        client.ok(
            "update_block",
            args("post_id", post, "revision", 2, "block_id", "heading", "markdown", "**New**"));
    assertEquals(3, revision(updated));
    var after = rows(post);
    assertEquals(List.copyOf(before.keySet()), List.copyOf(after.keySet()));
    after.forEach(
        (blockId, row) -> {
          if (!blockId.equals("heading")) {
            assertEquals(before.get(blockId), row, blockId);
          }
        });
    var heading = block(post, "heading");
    assertEquals("New", heading.path("text").asText());
    assertEquals("<strong>New</strong>", heading.path("richText").asText());
    assertEquals("center", heading.path("alignment").asText());

    var inserted =
        client.ok(
            "insert_blocks",
            args("post_id", post, "revision", 3, "position", "end", "markdown", "more"));
    var moved =
        client.ok(
            "move_block",
            args(
                "post_id",
                post,
                "revision",
                revision(inserted),
                "block_id",
                "divider",
                "position",
                "start"));
    var deleted =
        client.ok(
            "delete_block",
            args("post_id", post, "revision", revision(moved), "block_id", changed(inserted, 0)));
    assertEquals(6, revision(deleted));
    var end = rows(post);
    assertEquals("divider", end.keySet().iterator().next());
    assertEquals(after.size(), end.size());
    end.forEach((blockId, row) -> assertEquals(after.get(blockId), row, blockId));
  }

  @Test
  void writingBackWhatWasReadChangesNothing() throws Exception {
    UUID post = editorDraft();
    var before = rows(post);
    for (JsonNode view : client.ok("get_post", args("post_id", post)).path("blocks")) {
      var all =
          new ArrayList<Object>(
              List.of("post_id", post, "revision", 2, "block_id", view.path("id").asText()));
      String type = view.path("type").asText();
      if (view.has("markdown") || (type.equals("code") && view.has("text"))) {
        all.add("markdown");
        all.add(view.path(type.equals("code") ? "text" : "markdown").asText());
      } else if (type.equals("html-embed")) {
        all.addAll(List.of("html", view.path("html").asText()));
      } else if (type.equals("image")) {
        all.addAll(List.of("alt", view.path("alt").asText()));
      } else if (type.equals("url-embed")) {
        all.addAll(List.of("url", view.path("url").asText()));
      } else {
        continue;
      }
      var written = client.ok("update_block", args(all.toArray()));
      assertEquals(2, revision(written), type);
      assertEquals(0, written.path("changedBlockIds").size(), type);
    }
    assertEquals(before, rows(post));
  }

  @Test
  void convertsBetweenTextTypes() throws Exception {
    UUID post = editorDraft();
    client.ok(
        "update_block",
        args("post_id", post, "revision", 2, "block_id", "text", "type", "subheading"));
    var converted = block(post, "text");
    assertEquals("subheading", converted.path("type").asText());
    assertEquals("a <b>b</b>", converted.path("richText").asText());
    assertEquals("right", converted.path("alignment").asText());
    assertFalse(converted.has("dropCap"));
    assertTrue(
        client
            .error(
                "update_block",
                args("post_id", post, "revision", 3, "block_id", "table", "type", "text"))
            .contains("convert"));
  }

  @Test
  void neverSwitchesScriptsOn() throws Exception {
    var draft = draft("a");
    UUID post = id(draft);
    var inserted =
        client.ok(
            "insert_block",
            args(
                "post_id",
                post,
                "revision",
                revision(draft),
                "position",
                "end",
                "type",
                "html-embed",
                "html",
                "<script>1</script>",
                "scripts",
                true));
    assertFalse(block(post, changed(inserted, 0)).path("scripts").asBoolean(true));

    UUID editor = editorDraft();
    var resized =
        client.ok(
            "update_block",
            args("post_id", editor, "revision", 2, "block_id", "html", "height", 500));
    assertTrue(block(editor, "html").path("scripts").asBoolean(), "only the height changed");
    client.ok(
        "update_block",
        args(
            "post_id",
            editor,
            "revision",
            revision(resized),
            "block_id",
            "html",
            "html",
            "<p>b</p>",
            "scripts",
            true));
    assertFalse(block(editor, "html").path("scripts").asBoolean(true));
    assertEquals("<p>b</p>", block(editor, "html").path("html").asText());
  }

  @Test
  void refusesAStaleRevisionAndTheEditorSeesAgentChanges() throws Exception {
    var draft = draft("a");
    UUID post = id(draft);
    String block = changed(draft, 0);
    long read = revision(draft);
    client.ok(
        "update_block",
        args("post_id", post, "revision", read, "block_id", block, "markdown", "b"));
    var before = rows(post);
    for (String[] call :
        new String[][] {
          {
            "update_block",
            args("post_id", post, "revision", read, "block_id", block, "markdown", "c")
          },
          {
            "insert_blocks",
            args("post_id", post, "revision", read, "position", "end", "markdown", "c")
          },
          {
            "insert_block",
            args("post_id", post, "revision", read, "position", "end", "type", "text")
          },
          {
            "move_block",
            args("post_id", post, "revision", read, "block_id", block, "position", "end")
          },
          {"delete_block", args("post_id", post, "revision", read, "block_id", block)},
          {"update_post_settings", args("post_id", post, "revision", read, "title", "t")}
        }) {
      assertEquals(
          "The post changed; call get_post again and retry with the new revision",
          client.error(call[0], call[1]),
          call[0]);
    }
    assertEquals(before, rows(post));
    // The editor still holding the old revision is told of the conflict.
    var response = save(post, read, "PATCH", "{\"contentFormatVersion\":1,\"operations\":[]}");
    assertEquals(412, response.statusCode(), response.body());
  }

  @Test
  void anotherAuthorsPostDoesNotExist() throws Exception {
    var draft = draft("a");
    UUID post = id(draft);
    String block = changed(draft, 0);
    var stranger = connect(world.reader(), "posts:write");
    var before = rows(post);
    for (String target : new String[] {post.toString(), UUID.randomUUID().toString()}) {
      for (String[] call :
          new String[][] {
            {
              "update_block",
              args("post_id", target, "revision", 2, "block_id", block, "markdown", "c")
            },
            {
              "insert_blocks",
              args("post_id", target, "revision", 2, "position", "end", "markdown", "c")
            },
            {
              "insert_block",
              args("post_id", target, "revision", 9, "position", "end", "type", "text")
            },
            {
              "move_block",
              args("post_id", target, "revision", 2, "block_id", block, "position", "end")
            },
            {"delete_block", args("post_id", target, "revision", 2, "block_id", block)},
            {"update_post_settings", args("post_id", target, "revision", 2, "title", "t")}
          }) {
        assertEquals("Post not found", stranger.error(call[0], call[1]), call[0]);
      }
    }
    assertEquals(before, rows(post));
  }

  @Test
  void aTokenWithoutPostsWriteCannotWrite() throws Exception {
    var draft = draft("a");
    var reader = connect(author);
    String post = id(draft).toString();
    String block = changed(draft, 0);
    for (String[] call :
        new String[][] {
          {"create_draft", args("client_request_id", "r")},
          {
            "update_block", args("post_id", post, "revision", 2, "block_id", block, "markdown", "c")
          },
          {
            "insert_blocks",
            args("post_id", post, "revision", 2, "position", "end", "markdown", "c")
          },
          {"insert_block", args("post_id", post, "revision", 2, "position", "end", "type", "text")},
          {
            "move_block", args("post_id", post, "revision", 2, "block_id", block, "position", "end")
          },
          {"delete_block", args("post_id", post, "revision", 2, "block_id", block)},
          {"update_post_settings", args("post_id", post, "revision", 2, "title", "t")}
        }) {
      assertTrue(reader.error(call[0], call[1]).contains("posts:write"), call[0]);
    }
    assertEquals(2, stored(id(draft)).path("revision").asLong());
    assertEquals(1, reader.ok("list_posts", "{}").path("posts").size());
  }

  @Test
  void keepsAtLeastOneBlock() throws Exception {
    var draft = draft("a");
    assertTrue(
        client
            .error(
                "delete_block",
                args("post_id", id(draft), "revision", 2, "block_id", changed(draft, 0)))
            .contains("at least one block"));
    assertTrue(
        client
            .error("delete_block", args("post_id", id(draft), "revision", 2, "block_id", "nope"))
            .contains("block_id"));
  }

  @Test
  void refusesAPostThatWouldGrowPastItsLimits() throws Exception {
    var draft = draft("a\n\n".repeat(399));
    assertTrue(
        client
            .error(
                "insert_blocks",
                args("post_id", id(draft), "revision", 2, "position", "end", "markdown", "b\n\nc"))
            .contains("400 blocks"));
    var big = draft("a");
    long revision = 2;
    String chunk = "x".repeat(50_000);
    String refusal = null;
    for (int i = 0; i < 25 && refusal == null; i++) {
      var result =
          client.call(
              "insert_block",
              args(
                  "post_id",
                  id(big),
                  "revision",
                  revision,
                  "position",
                  "end",
                  "type",
                  "code",
                  "markdown",
                  chunk));
      if (result.path("isError").asBoolean()) {
        refusal = McpClient.text(result);
      } else {
        revision++;
      }
    }
    assertTrue(refusal != null && refusal.contains("1 MB"), String.valueOf(refusal));
  }

  @Test
  void anImageMustBeTheAuthorsOwn() throws Exception {
    var draft = draft("a");
    UUID foreign = asset(world.reader());
    for (Object picture : new Object[] {foreign, UUID.randomUUID()}) {
      String refusal =
          client.error(
              "insert_block",
              args(
                  "post_id",
                  id(draft),
                  "revision",
                  2,
                  "position",
                  "end",
                  "type",
                  "image",
                  "asset_id",
                  picture,
                  "alt",
                  "x"));
      assertTrue(refusal.contains("asset_id"), refusal);
      assertTrue(
          client
              .error(
                  "update_post_settings",
                  args("post_id", id(draft), "revision", 2, "cover_asset_id", picture))
              .contains("asset_id"));
    }
    assertEquals(2, stored(id(draft)).path("revision").asLong());
  }

  @Test
  void updatesSettingsWithoutTouchingBlocks() throws Exception {
    UUID post = editorDraft();
    var before = rows(post);
    UUID cover = asset(author);
    var written =
        client.ok(
            "update_post_settings",
            args(
                "post_id",
                post,
                "revision",
                2,
                "title",
                "A title",
                "description",
                "About",
                "tags",
                List.of(" Java ", "Big  Data"),
                "canonical_url",
                "https://example.com/a",
                "theme",
                "blue",
                "width",
                "wide",
                "cover_asset_id",
                cover));
    assertEquals(3, revision(written));
    assertEquals(0, written.path("changedBlockIds").size());
    assertEquals(before, rows(post));
    var settings = client.ok("get_post", args("post_id", post)).path("settings");
    assertEquals(
        json.readTree(
            """
            {"title":"A title","description":"About","tags":["Java","Big Data"],
             "canonicalUrl":"https://example.com/a","theme":"blue","width":"wide",
             "coverAssetId":"%s"}"""
                .formatted(cover)),
        settings);

    // One setting changes; the others stay. Empty clears.
    var cleared =
        client.ok(
            "update_post_settings",
            args(
                "post_id",
                post,
                "revision",
                3,
                "cover_asset_id",
                "",
                "canonical_url",
                "",
                "tags",
                List.of(),
                "width",
                "normal"));
    var after = client.ok("get_post", args("post_id", post)).path("settings");
    assertTrue(after.path("coverAssetId").isNull());
    assertTrue(after.path("canonicalUrl").isNull());
    assertEquals(0, after.path("tags").size());
    assertEquals("normal", after.path("width").asText());
    assertEquals("A title", after.path("title").asText());
    assertEquals("blue", after.path("theme").asText());

    var same =
        client.ok(
            "update_post_settings",
            args("post_id", post, "revision", revision(cleared), "title", "A title"));
    assertEquals(revision(cleared), revision(same));
    assertEquals(before, rows(post));
  }

  @Test
  void saysWhichSettingIsWrong() throws Exception {
    var draft = draft("a");
    Object[][] wrong = {
      {"title", "x".repeat(181)},
      {"description", "x".repeat(5_001)},
      {"tags", List.of("a", "b", "c", "d", "e", "f")},
      {"tags", List.of("a", "A")},
      {"tags", List.of(" ")},
      {"tags", List.of("x".repeat(81))},
      {"canonical_url", "http://example.com"},
      {"canonical_url", "https://a b"},
      {"cover_asset_id", "nope"}
    };
    for (Object[] setting : wrong) {
      String refusal =
          client.error(
              "update_post_settings",
              args("post_id", id(draft), "revision", 2, (String) setting[0], setting[1]));
      String name = setting[0].equals("cover_asset_id") ? "asset_id" : (String) setting[0];
      assertTrue(refusal.contains(name), refusal);
    }
    assertTrue(
        client
            .error("update_post_settings", args("post_id", id(draft), "revision", 2))
            .contains("Nothing to change"));
    assertEquals(2, stored(id(draft)).path("revision").asLong());
  }

  @Test
  void refusesValuesOutsideTheListedOnes() throws Exception {
    var draft = draft("a");
    var response =
        client.request(
            "tools/call",
            "{\"name\":\"insert_block\",\"arguments\":%s}"
                .formatted(
                    args("post_id", id(draft), "revision", 2, "position", "end", "type", "video")));
    assertTrue(
        response.has("error") || response.path("result").path("isError").asBoolean(),
        response.toString());
    assertEquals(2, stored(id(draft)).path("revision").asLong());
  }

  @Test
  void stopsAfterSixtyEditsAMinute() throws Exception {
    String missing = args("post_id", UUID.randomUUID(), "revision", 1, "title", "t");
    for (int i = 0; i < 60; i++) {
      assertEquals("Post not found", client.error("update_post_settings", missing));
    }
    assertTrue(client.error("update_post_settings", missing).startsWith("Too many requests"));
  }

  @Test
  void stopsAfterTwentyNewDraftsAnHourButStillAnswersRetries() throws Exception {
    var first = create("client_request_id", "draft-0");
    for (int i = 1; i < 20; i++) {
      create("client_request_id", "draft-" + i);
    }
    assertTrue(
        client
            .error("create_draft", args("client_request_id", "draft-20"))
            .startsWith("Too many requests"));
    assertEquals(id(first), id(create("client_request_id", "draft-0")));
    assertEquals(20, client.ok("list_posts", "{}").path("posts").size());
  }
}
