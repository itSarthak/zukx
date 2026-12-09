package com.zukx.features.engagement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.features.posts.PostLifecycleService;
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
class CommentContextTest {
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @Inject PostLifecycleService lifecycle;
  @TestHTTPResource URI base;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  EngagementWorld world;

  @BeforeEach
  void world() {
    world = new EngagementWorld(database, json, base, key);
  }

  @Test
  void returnsTheRootToTargetPathWithSiblingCursors() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    world.say(reader, post.postId(), null, "Root one");
    UUID secondRoot = world.say(reader, post.postId(), null, "Root two");
    world.say(reader, post.postId(), secondRoot, "Child one");
    UUID child = world.say(reader, post.postId(), secondRoot, "Child two");
    UUID grandchild = world.say(reader, post.postId(), child, "Grandchild");

    var response =
        world.call(
            null, "GET", "/posts/" + post.postId() + "/comments/" + grandchild + "/context", null);
    assertEquals(200, response.statusCode());
    JsonNode context = world.read(response);
    JsonNode path = context.path("path");
    assertEquals(3, path.size());
    assertEquals(secondRoot.toString(), path.get(0).path("id").asText());
    assertEquals(child.toString(), path.get(1).path("id").asText());
    assertEquals(grandchild.toString(), path.get(2).path("id").asText());
    assertEquals(grandchild.toString(), context.path("target").path("id").asText());
    assertEquals("Grandchild", context.path("target").path("body").asText());

    // The cursor positions a sibling listing so the node is the first item returned.
    String rootCursor = path.get(0).path("siblingsCursor").asText();
    assertTrue(!rootCursor.isEmpty() && !"null".equals(rootCursor), "Root two follows root one");
    JsonNode roots = world.list(null, post.postId(), "?cursor=" + rootCursor);
    assertEquals(secondRoot.toString(), roots.path("items").get(0).path("id").asText());
    JsonNode children =
        world.list(
            null,
            post.postId(),
            "?parentId=" + secondRoot + "&cursor=" + path.get(1).path("siblingsCursor").asText());
    assertEquals(child.toString(), children.path("items").get(0).path("id").asText());
    assertTrue(path.get(2).path("siblingsCursor").isNull(), "The only grandchild starts its list");
  }

  @Test
  void aVeryDeepThreadResolvesInOneQueryWithACursorForEveryLevelThatHasAnEarlierSibling()
      throws Exception {
    Seed post = world.post();
    int depth = 40;
    UUID parent = null;
    UUID last = null;
    var earlier = new java.util.ArrayList<UUID>();
    for (int level = 0; level < depth; level++) {
      // An earlier sibling at this level makes the next comment a second child, with a cursor.
      earlier.add(world.say(world.reader(), post.postId(), parent, "Sibling " + level));
      last = world.say(world.reader(), post.postId(), parent, "Level " + level);
      parent = last;
    }
    var response =
        world.call(null, "GET", "/posts/" + post.postId() + "/comments/" + last + "/context", null);
    assertEquals(200, response.statusCode());
    JsonNode path = world.read(response).path("path");
    assertEquals(depth, path.size());
    for (int level = 0; level < depth; level++) {
      assertTrue(
          !path.get(level).path("siblingsCursor").isNull(),
          "Level " + level + " has an earlier sibling, so it needs a cursor");
    }
    // The first cursor lists the root level starting at the path's own root comment.
    JsonNode roots =
        world.list(null, post.postId(), "?cursor=" + path.get(0).path("siblingsCursor").asText());
    assertEquals(path.get(0).path("id").asText(), roots.path("items").get(0).path("id").asText());
  }

  @Test
  void aFirstSiblingNeedsNoCursor() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    UUID root = world.say(reader, post.postId(), null, "Only root");
    JsonNode context =
        world.read(
            world.call(
                null, "GET", "/posts/" + post.postId() + "/comments/" + root + "/context", null));
    assertTrue(context.path("path").get(0).path("siblingsCursor").isNull());
  }

  @Test
  void answers404ForMissingRemovedOrUnavailableTargets() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    UUID id = world.say(reader, post.postId(), null, "Body");
    String path = "/posts/" + post.postId() + "/comments/";

    assertEquals(
        404, world.call(null, "GET", path + UUID.randomUUID() + "/context", null).statusCode());
    UUID otherPost = world.post().postId();
    assertEquals(
        404,
        world
            .call(null, "GET", "/posts/" + otherPost + "/comments/" + id + "/context", null)
            .statusCode());

    world.call(reader, "DELETE", path + id, null);
    assertEquals(404, world.call(null, "GET", path + id + "/context", null).statusCode());

    UUID live = world.say(reader, post.postId(), null, "Live");
    long revision = world.count("SELECT revision FROM posts WHERE id = ?", post.postId());
    lifecycle.apply(post.authorId(), post.postId(), revision, PostLifecycleService.Action.ARCHIVE);
    assertEquals(404, world.call(null, "GET", path + live + "/context", null).statusCode());
  }

  @Test
  void keepsRemovedAncestorsInThePathAsPlaceholders() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    UUID parent = world.say(reader, post.postId(), null, "Parent");
    UUID child = world.say(world.reader(), post.postId(), parent, "Child");
    world.call(reader, "DELETE", "/posts/" + post.postId() + "/comments/" + parent, null);
    var response =
        world.call(
            null, "GET", "/posts/" + post.postId() + "/comments/" + child + "/context", null);
    assertEquals(200, response.statusCode());
    assertEquals(2, world.read(response).path("path").size());
  }
}
