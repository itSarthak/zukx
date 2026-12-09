package com.zukx.features.engagement;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zukx.features.engagement.service.EngagementVisibility;
import com.zukx.features.posts.PostLifecycleService;
import com.zukx.features.profile.ProfileService;
import com.zukx.support.AuthorPublishingFixtures;
import com.zukx.support.AuthorPublishingFixtures.Seed;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.Test;

@QuarkusTest
class EngagementVisibilityTest {
  @Inject AgroalDataSource database;
  @Inject EngagementVisibility visibility;
  @Inject PostLifecycleService lifecycle;
  @Inject ProfileService profiles;

  @Test
  void aPublishedPostByAPublicAuthorIsEngageable() throws Exception {
    Seed seed = seed();
    assertTrue(engageable(seed.postId()));
  }

  @Test
  void archivingTheArticleWithholdsItAndRestoringAnUnpublishedCopyDoesNotReturnIt()
      throws Exception {
    Seed seed = seed();
    lifecycle.apply(seed.authorId(), seed.postId(), revision(seed.postId()), action("ARCHIVE"));
    assertFalse(engageable(seed.postId()));
    lifecycle.apply(seed.authorId(), seed.postId(), revision(seed.postId()), action("RESTORE"));
    assertFalse(engageable(seed.postId()), "A restored draft has no publication");
  }

  @Test
  void unpublishingWithholdsTheArticle() throws Exception {
    Seed seed = seed();
    lifecycle.apply(seed.authorId(), seed.postId(), revision(seed.postId()), action("UNPUBLISH"));
    assertFalse(engageable(seed.postId()));
  }

  @Test
  void aPrivateAuthorWithholdsTheirArticlesAndGoingPublicReturnsThem() throws Exception {
    Seed seed = seed();
    profiles.visibility(seed.authorId(), new ProfileService.Visibility("private"));
    assertFalse(engageable(seed.postId()));
    profiles.visibility(seed.authorId(), new ProfileService.Visibility("public"));
    assertTrue(engageable(seed.postId()));
  }

  @Test
  void deletingTheArticleWithholdsIt() throws Exception {
    Seed seed = seed();
    lifecycle.apply(seed.authorId(), seed.postId(), revision(seed.postId()), action("DELETE"));
    assertFalse(engageable(seed.postId()));
  }

  @Test
  void unknownPostsAreNotEngageable() throws Exception {
    assertFalse(engageable(UUID.randomUUID()));
  }

  @Test
  void writesRejectUnavailablePostsInsideTheirTransactionWith404() throws Exception {
    Seed live = seed();
    Seed archived = seed();
    lifecycle.apply(
        archived.authorId(), archived.postId(), revision(archived.postId()), action("ARCHIVE"));
    try (var connection = database.getConnection()) {
      connection.setAutoCommit(false);
      visibility.requireForWrite(connection, live.postId());
      var missing =
          assertThrows(
              WebApplicationException.class,
              () -> visibility.requireForWrite(connection, archived.postId()));
      assertTrue(missing.getResponse().getStatus() == 404);
      connection.rollback();
    }
  }

  private boolean engageable(UUID post) throws SQLException {
    try (Connection connection = database.getConnection()) {
      return visibility.isEngageable(connection, post);
    }
  }

  private Seed seed() throws SQLException {
    try (var connection = database.getConnection()) {
      connection.setAutoCommit(false);
      Seed seed = AuthorPublishingFixtures.seedPublishedPost(connection);
      connection.commit();
      return seed;
    }
  }

  private long revision(UUID post) throws SQLException {
    try (var connection = database.getConnection();
        var query = connection.prepareStatement("SELECT revision FROM posts WHERE id = ?")) {
      query.setObject(1, post);
      try (var row = query.executeQuery()) {
        row.next();
        return row.getLong(1);
      }
    }
  }

  private static PostLifecycleService.Action action(String name) {
    return PostLifecycleService.Action.valueOf(name);
  }
}
