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
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What list_posts says about published posts, which it reads together rather than one by one. */
@QuarkusTest
class McpListPostsTest {
  private static final String BODY = "{\"id\":\"a\",\"type\":\"text\",\"text\":\"one\"}";

  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @TestHTTPResource URI base;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  EngagementWorld world;
  UUID author;

  @BeforeEach
  void world() throws Exception {
    world = new EngagementWorld(database, json, base, key);
    author = world.reader();
  }

  private long change(String path, long revision, String body) throws Exception {
    var request =
        EngagementApi.request(base, key, author, path)
            .header("Content-Type", "application/json")
            .header("If-Match", "\"revision-" + revision + "\"")
            .PUT(BodyPublishers.ofString(body))
            .build();
    var response = world.http.send(request, BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), response.body());
    return world.read(response).path("revision").asLong();
  }

  private long save(UUID post, long revision, String blocks, String tags) throws Exception {
    return change(
        "/me/posts/" + post + "/draft",
        revision,
        ("{\"contentFormatVersion\":1,\"title\":\"Title\",\"description\":\"About\","
                + "\"tagLabels\":%s,\"blocks\":[%s]}")
            .formatted(tags, blocks));
  }

  /** A published post: its id and the revision to save the next draft against. */
  private Map.Entry<UUID, Long> published(String slug) throws Exception {
    UUID id = UUID.randomUUID();
    var created = world.call(author, "POST", "/me/posts", "{\"id\":\"" + id + "\"}");
    assertEquals(200, created.statusCode(), created.body());
    long revision = save(id, 1, BODY, "[\"One\",\"Two\"]");
    return Map.entry(
        id,
        change("/me/posts/" + id + "/publication", revision, "{\"slug\":\"%s\"}".formatted(slug)));
  }

  private Map<String, JsonNode> list() throws Exception {
    var client = new McpClient(base, AgentTokens.create(world, author).value());
    client.connect();
    var posts = new HashMap<String, JsonNode>();
    client.ok("list_posts", "{}").path("posts").forEach(p -> posts.put(p.path("id").asText(), p));
    return posts;
  }

  @Test
  void saysWhichPublishedPostsReadersSeeAnOlderVersionOf() throws Exception {
    var untouched = published("untouched");
    var note = published("note");
    var text = published("text");
    var tags = published("tags");
    save(
        note.getKey(),
        note.getValue(),
        BODY + ",{\"id\":\"n\",\"type\":\"private-note\",\"text\":\"for me\"}",
        "[\"One\",\"Two\"]");
    save(text.getKey(), text.getValue(), BODY.replace("one", "two"), "[\"One\",\"Two\"]");
    save(tags.getKey(), tags.getValue(), BODY, "[\"Two\",\"One\"]");

    var posts = list();
    assertEquals(4, posts.size());
    for (var expected : Map.of(untouched, false, note, false, text, true, tags, true).entrySet()) {
      var item = posts.get(expected.getKey().getKey().toString());
      assertEquals("published", item.path("status").asText());
      assertEquals(
          expected.getValue(), item.path("hasUnpublishedChanges").asBoolean(), item.toString());
      assertTrue(item.path("publicUrl").asText().endsWith("/" + item.path("slug").asText()));
    }
  }

  @Test
  void aPrivateAccountsPostsHaveASlugButNoPublicAddress() throws Exception {
    var post = published("hidden");
    world.setVisibility(author, 2);
    var item = list().get(post.getKey().toString());
    assertEquals("hidden", item.path("slug").asText());
    assertTrue(item.path("publicUrl").isNull());
    assertFalse(item.path("hasUnpublishedChanges").asBoolean());
  }
}
