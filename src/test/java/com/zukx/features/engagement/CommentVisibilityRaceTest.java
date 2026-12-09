package com.zukx.features.engagement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.features.engagement.service.EngagementVisibility;
import com.zukx.features.posts.PostLifecycleService;
import com.zukx.support.AuthorPublishingFixtures.Seed;
import com.zukx.support.EngagementWorld;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpResponse;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A comment write racing an archive or privacy change must never land on an unavailable post. The
 * write holds a shared lock on the post and author rows; lifecycle changes need them exclusively,
 * so the two serialize in either order.
 */
@QuarkusTest
class CommentVisibilityRaceTest {
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @Inject EngagementVisibility visibility;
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
  void anArchiveWaitsForAnInFlightCommentWriteToCommit() throws Exception {
    Seed post = world.post();
    long revision = world.count("SELECT revision FROM posts WHERE id = ?", post.postId());
    try (var write = database.getConnection()) {
      write.setAutoCommit(false);
      visibility.requireForWrite(write, post.postId());

      var archive =
          CompletableFuture.runAsync(
              () -> {
                try {
                  lifecycle.apply(
                      post.authorId(),
                      post.postId(),
                      revision,
                      PostLifecycleService.Action.ARCHIVE);
                } catch (Exception failure) {
                  throw new IllegalStateException(failure);
                }
              });
      assertThrows(
          TimeoutException.class,
          () -> archive.get(700, TimeUnit.MILLISECONDS),
          "The archive must wait while a comment write holds the post");
      write.commit();
      archive.get(10, TimeUnit.SECONDS);
    }
  }

  @Test
  void aCommentWriteWaitsForAnInFlightArchiveThenFindsThePostUnavailable() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    try (var archive = database.getConnection()) {
      archive.setAutoCommit(false);
      try (var statement =
          archive.prepareStatement("SELECT id FROM posts WHERE id = ? FOR UPDATE")) {
        statement.setObject(1, post.postId());
        statement.executeQuery().close();
      }
      try (var statement = archive.prepareStatement("DELETE FROM publications WHERE post_id = ?")) {
        statement.setObject(1, post.postId());
        statement.executeUpdate();
      }
      try (var statement =
          archive.prepareStatement(
              "UPDATE posts SET lifecycle_state_code = 2, updated_at = now(), revision = revision + 1 WHERE id = ?")) {
        statement.setObject(1, post.postId());
        statement.executeUpdate();
      }

      CompletableFuture<HttpResponse<String>> comment =
          CompletableFuture.supplyAsync(
              () -> {
                try {
                  return world.comment(reader, post.postId(), UUID.randomUUID(), null, "Late");
                } catch (Exception failure) {
                  throw new IllegalStateException(failure);
                }
              });
      assertThrows(TimeoutException.class, () -> comment.get(700, TimeUnit.MILLISECONDS));
      archive.commit();
      assertEquals(404, comment.get(10, TimeUnit.SECONDS).statusCode());
    }
    assertEquals(0, world.count("SELECT count(*) FROM comments WHERE post_id = ?", post.postId()));
  }

  @Test
  void aPrivacyChangeAlsoSerializesWithCommentWrites() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    try (var privacy = database.getConnection()) {
      privacy.setAutoCommit(false);
      try (var statement =
          privacy.prepareStatement("UPDATE authors SET visibility_code = 2 WHERE id = ?")) {
        statement.setObject(1, post.authorId());
        statement.executeUpdate();
      }
      CompletableFuture<HttpResponse<String>> comment =
          CompletableFuture.supplyAsync(
              () -> {
                try {
                  return world.comment(reader, post.postId(), UUID.randomUUID(), null, "Late");
                } catch (Exception failure) {
                  throw new IllegalStateException(failure);
                }
              });
      assertThrows(TimeoutException.class, () -> comment.get(700, TimeUnit.MILLISECONDS));
      privacy.commit();
      assertEquals(404, comment.get(10, TimeUnit.SECONDS).statusCode());
    }
    assertEquals(0, world.count("SELECT count(*) FROM comments WHERE post_id = ?", post.postId()));
  }

  @Test
  void aCommitBeforeTheArchiveIsKept() throws Exception {
    Seed post = world.post();
    UUID reader = world.reader();
    assertEquals(
        201, world.comment(reader, post.postId(), UUID.randomUUID(), null, "Early").statusCode());
    long revision = world.count("SELECT revision FROM posts WHERE id = ?", post.postId());
    lifecycle.apply(post.authorId(), post.postId(), revision, PostLifecycleService.Action.ARCHIVE);
    assertEquals(1, world.count("SELECT count(*) FROM comments WHERE post_id = ?", post.postId()));
    assertFalse(visibilityOf(post.postId()));
  }

  private boolean visibilityOf(UUID post) throws Exception {
    try (var connection = database.getConnection()) {
      return visibility.isEngageable(connection, post);
    }
  }
}
