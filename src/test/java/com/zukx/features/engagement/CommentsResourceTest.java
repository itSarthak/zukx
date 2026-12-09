package com.zukx.features.engagement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.features.engagement.service.AvatarTone;
import com.zukx.features.posts.PostLifecycleService;
import com.zukx.support.AuthorPublishingFixtures.Seed;
import com.zukx.support.EngagementApi;
import com.zukx.support.EngagementWorld;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.ArrayList;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class CommentsResourceTest {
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
  void createsACommentWithTheContractShape() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    UUID id = UUID.randomUUID();
    var response = world.comment(reader, post.postId(), id, null, "  Hello\nthere  ");
    assertEquals(201, response.statusCode());
    assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
    JsonNode comment = world.read(response);
    assertEquals(id.toString(), comment.path("id").asText());
    assertTrue(comment.path("parentId").isNull());
    assertEquals(
        "Hello\nthere", comment.path("body").asText(), "Surrounding whitespace is trimmed");
    assertFalse(comment.path("removed").asBoolean());
    assertEquals(0, comment.path("likeCount").asInt());
    assertEquals(0, comment.path("replyCount").asInt());
    assertEquals("Fixture", comment.path("author").path("displayName").asText());
    assertEquals(AvatarTone.of(reader), comment.path("author").path("avatarTone").asInt());
    assertFalse(comment.path("author").path("isArticleAuthor").asBoolean());
    assertTrue(comment.path("viewer").path("isOwner").asBoolean());
    assertFalse(comment.path("viewer").path("liked").asBoolean());
    assertFalse(response.body().contains("@example.test"), "Emails never appear");
  }

  @Test
  void showsAnyPublicCommentersProfileImageButNeverAPrivateAccounts() throws Exception {
    Seed post = world.post();
    UUID asset = UUID.randomUUID();
    UUID reader = world.readerWithPhoto(asset);
    world.say(reader, post.postId(), null, "With a photo");
    world.say(world.reader(), post.postId(), null, "No photo");

    JsonNode roots = world.list(reader, post.postId(), null).path("items");
    assertEquals(asset.toString(), roots.get(0).path("author").path("avatarAssetId").asText());
    assertFalse(
        roots.get(1).path("author").has("avatarAssetId"), "No image means the field is omitted");
    assertFalse(
        roots.get(0).path("author").has("avatarSeed"), "A public picture needs no stand-in");
    assertTrue(
        roots.get(1).path("author").has("avatarSeed"), "No picture means the client picks one");

    world.setVisibility(reader, 2);
    roots = world.list(world.reader(), post.postId(), null).path("items");
    assertEquals("With a photo", roots.get(0).path("body").asText());
    assertFalse(
        roots.get(0).path("author").has("avatarAssetId"),
        "A private account's image is not handed out");
    int seed = roots.get(0).path("author").path("avatarSeed").asInt(-1);
    assertTrue(seed >= 0, "A private account gets a stand-in illustration seed");
    assertEquals(
        seed,
        world
            .list(world.reader(), post.postId(), null)
            .path("items")
            .get(0)
            .path("author")
            .path("avatarSeed")
            .asInt(-2),
        "The same account always gets the same illustration");
    assertFalse(
        roots.get(0).toString().contains(reader.toString()), "The account id is never sent");
  }

  @Test
  void marksTheArticleAuthorsOwnComments() throws Exception {
    Seed post = world.post();
    UUID id = UUID.randomUUID();
    var comment =
        world.read(world.comment(post.authorId(), post.postId(), id, null, "From the author"));
    assertTrue(comment.path("author").path("isArticleAuthor").asBoolean());
  }

  @Test
  void anIdenticalReplayReturns200WithoutASecondRowAndADifferentBodyConflicts() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    UUID id = UUID.randomUUID();
    assertEquals(201, world.comment(reader, post.postId(), id, null, "Once").statusCode());
    var replay = world.comment(reader, post.postId(), id, null, "Once");
    assertEquals(200, replay.statusCode());
    assertEquals("Once", world.read(replay).path("body").asText());
    assertEquals(1, world.count("SELECT count(*) FROM comments WHERE post_id = ?", post.postId()));

    assertEquals(409, world.comment(reader, post.postId(), id, null, "Changed").statusCode());
    assertEquals(
        409,
        world.comment(world.reader(), post.postId(), id, null, "Once").statusCode(),
        "Another account cannot take over an id");
  }

  @Test
  void validatesBodyLengthInCodePointsAfterTrimming() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    assertEquals(
        422, world.comment(reader, post.postId(), UUID.randomUUID(), null, "").statusCode());
    assertEquals(
        422, world.comment(reader, post.postId(), UUID.randomUUID(), null, " \n\t ").statusCode());
    assertEquals(
        201,
        world
            .comment(reader, post.postId(), UUID.randomUUID(), null, "😀".repeat(5000))
            .statusCode(),
        "5,000 emoji are 5,000 code points even though they are 10,000 UTF-16 units");
    assertEquals(
        422,
        world
            .comment(reader, post.postId(), UUID.randomUUID(), null, "😀".repeat(5001))
            .statusCode());
    assertEquals(
        422,
        world
            .call(
                reader,
                "POST",
                "/posts/" + post.postId() + "/comments",
                "{\"id\":\"not-a-uuid\",\"body\":\"x\"}")
            .statusCode());
    assertEquals(
        422,
        world
            .call(
                reader,
                "POST",
                "/posts/" + post.postId() + "/comments",
                "{\"id\":\"" + UUID.randomUUID() + "\"}")
            .statusCode());
  }

  @Test
  void rejectsAParentFromAnotherPostAndAllowsRepliesToRemovedComments() throws Exception {
    Seed post = world.post();
    Seed other = world.post();
    UUID reader = world.reader();
    UUID foreign = world.say(reader, other.postId(), null, "Elsewhere");
    assertEquals(
        422,
        world.comment(reader, post.postId(), UUID.randomUUID(), foreign, "Reply").statusCode());
    assertEquals(
        422,
        world
            .comment(reader, post.postId(), UUID.randomUUID(), UUID.randomUUID(), "Reply")
            .statusCode());

    UUID parent = world.say(reader, post.postId(), null, "Parent");
    assertEquals(
        200,
        world
            .call(reader, "DELETE", "/posts/" + post.postId() + "/comments/" + parent, null)
            .statusCode());
    assertEquals(
        201,
        world
            .comment(world.reader(), post.postId(), UUID.randomUUID(), parent, "Reply to removed")
            .statusCode());
  }

  @Test
  void onlyTheOwnerDeletesAndDeletionIsIdempotentWithARemovedShape() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    UUID stranger = world.reader();
    UUID id = world.say(reader, post.postId(), null, "Secret words");
    String path = "/posts/" + post.postId() + "/comments/" + id;

    assertEquals(404, world.call(stranger, "DELETE", path, null).statusCode());
    assertEquals(
        404,
        world.call(post.authorId(), "DELETE", path, null).statusCode(),
        "Not even the article author removes someone else's comment here");
    for (int i = 0; i < 2; i++) {
      var removed = world.call(reader, "DELETE", path, null);
      assertEquals(200, removed.statusCode());
      JsonNode comment = world.read(removed);
      assertTrue(comment.path("removed").asBoolean());
      assertFalse(comment.has("body"));
      assertFalse(comment.has("likeCount"));
      assertEquals("[deleted]", comment.path("author").path("displayName").asText());
      assertFalse(removed.body().contains("Secret words"));
    }
    assertEquals(
        "",
        world.count("SELECT count(*) FROM comments WHERE id = ? AND body = ''", id) == 1 ? "" : "x",
        "The body is cleared in storage");
    assertEquals(
        404,
        world
            .call(
                reader,
                "DELETE",
                "/posts/" + post.postId() + "/comments/" + UUID.randomUUID(),
                null)
            .statusCode());
  }

  @Test
  void removedCommentsHideTheirContentButKeepTheirReplies() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    UUID parent = world.say(reader, post.postId(), null, "Parent body");
    world.say(world.reader(), post.postId(), parent, "Child body");
    world.call(reader, "DELETE", "/posts/" + post.postId() + "/comments/" + parent, null);

    JsonNode roots = world.list(null, post.postId(), null);
    assertEquals(1, roots.path("items").size());
    JsonNode removed = roots.path("items").get(0);
    assertTrue(removed.path("removed").asBoolean());
    assertFalse(removed.has("body"));
    assertEquals(1, removed.path("replyCount").asInt());
    JsonNode children = world.list(null, post.postId(), "?parentId=" + parent);
    assertEquals("Child body", children.path("items").get(0).path("body").asText());
  }

  @Test
  void listsRootsThenOneLevelOfChildrenOldestFirstWithKeysetPaging() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    var ids = new ArrayList<UUID>();
    for (int i = 0; i < 5; i++) {
      ids.add(world.say(reader, post.postId(), null, "Root " + i));
    }
    UUID reply = world.say(reader, post.postId(), ids.get(0), "Reply");
    world.say(reader, post.postId(), reply, "Grandchild");

    JsonNode first = world.list(null, post.postId(), "?limit=2");
    assertEquals(2, first.path("items").size());
    assertEquals(ids.get(0).toString(), first.path("items").get(0).path("id").asText());
    assertEquals(1, first.path("items").get(0).path("replyCount").asInt());
    assertTrue(first.path("items").get(0).path("viewer").isNull(), "Guests see no viewer state");
    String cursor = first.path("nextCursor").asText();
    JsonNode second = world.list(null, post.postId(), "?limit=2&cursor=" + cursor);
    assertEquals(ids.get(2).toString(), second.path("items").get(0).path("id").asText());
    JsonNode last =
        world.list(null, post.postId(), "?limit=2&cursor=" + second.path("nextCursor").asText());
    assertEquals(1, last.path("items").size());
    assertTrue(last.path("nextCursor").isNull());

    JsonNode children = world.list(null, post.postId(), "?parentId=" + ids.get(0));
    assertEquals(1, children.path("items").size());
    assertEquals(reply.toString(), children.path("items").get(0).path("id").asText());
    assertEquals(
        1, children.path("items").get(0).path("replyCount").asInt(), "Counts per page are batched");
    assertEquals(
        422,
        world
            .call(null, "GET", "/posts/" + post.postId() + "/comments?cursor=bogus", null)
            .statusCode());
    assertEquals(
        422,
        world
            .call(
                null,
                "GET",
                "/posts/"
                    + post.postId()
                    + "/comments?cursor="
                    + cursor
                    + "&parentId="
                    + ids.get(0),
                null)
            .statusCode(),
        "A cursor is bound to the list it came from");
    assertEquals(
        422,
        world
            .call(null, "GET", "/posts/" + post.postId() + "/comments?limit=0", null)
            .statusCode());
  }

  @Test
  void capsTheLimitAtFifty() throws Exception {
    Seed post = world.post();
    try (var connection = database.getConnection()) {
      for (int i = 0; i < 55; i++) {
        try (var insert =
            connection.prepareStatement(
                "INSERT INTO comments (id, post_id, author_id, body, request_fingerprint) VALUES (?, ?, ?, 'x', ?)")) {
          insert.setObject(1, UUID.randomUUID());
          insert.setObject(2, post.postId());
          insert.setObject(3, post.authorId());
          insert.setBytes(4, new byte[32]);
          insert.executeUpdate();
        }
      }
    }
    assertEquals(50, world.list(null, post.postId(), "?limit=500").path("items").size());
    assertEquals(25, world.list(null, post.postId(), null).path("items").size());
  }

  @Test
  void showsAReaderTheirOwnAndLikedState() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    UUID id = world.say(reader, post.postId(), null, "Mine");
    UUID other = world.reader();
    world.call(other, "PUT", "/posts/" + post.postId() + "/comments/" + id + "/like", null);

    JsonNode asOther = world.list(other, post.postId(), null).path("items").get(0);
    assertTrue(asOther.path("viewer").path("liked").asBoolean());
    assertFalse(asOther.path("viewer").path("isOwner").asBoolean());
    assertEquals(1, asOther.path("likeCount").asInt());
    assertTrue(
        world
            .list(reader, post.postId(), null)
            .path("items")
            .get(0)
            .path("viewer")
            .path("isOwner")
            .asBoolean());
  }

  @Test
  void countsOnlyVisibleCommentsOnTheEngagementEndpoint() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    UUID gone = world.say(reader, post.postId(), null, "Gone");
    world.say(reader, post.postId(), null, "Stays");
    world.call(reader, "DELETE", "/posts/" + post.postId() + "/comments/" + gone, null);
    JsonNode engagement =
        world.read(world.call(null, "GET", "/posts/" + post.postId() + "/engagement", null));
    assertEquals(1, engagement.path("commentCount").asInt());
  }

  @Test
  void answers404EverywhereWhenThePostIsUnavailableAndRequiresASessionToWrite() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    UUID id = world.say(reader, post.postId(), null, "Before archive");
    long revision = world.count("SELECT revision FROM posts WHERE id = ?", post.postId());
    lifecycle.apply(post.authorId(), post.postId(), revision, PostLifecycleService.Action.ARCHIVE);

    assertEquals(
        404, world.call(null, "GET", "/posts/" + post.postId() + "/comments", null).statusCode());
    assertEquals(
        404, world.comment(reader, post.postId(), UUID.randomUUID(), null, "After").statusCode());
    assertEquals(
        404,
        world
            .call(reader, "DELETE", "/posts/" + post.postId() + "/comments/" + id, null)
            .statusCode());

    Seed live = world.post();
    var guest =
        world.http.send(
            EngagementApi.send(
                base,
                key,
                null,
                "POST",
                "/posts/" + live.postId() + "/comments",
                EngagementApi.comment(UUID.randomUUID(), null, "Guest")),
            BodyHandlers.discarding());
    assertEquals(401, guest.statusCode());
  }

  @Test
  void limitsCommentsToTenPerMinutePerAccount() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    for (int i = 0; i < 10; i++) {
      assertEquals(
          201, world.comment(reader, post.postId(), UUID.randomUUID(), null, "n" + i).statusCode());
    }
    var limited = world.comment(reader, post.postId(), UUID.randomUUID(), null, "eleventh");
    assertEquals(429, limited.statusCode());
    assertTrue(limited.headers().firstValue("Retry-After").isPresent());
  }
}
