package com.zukx.features.posts;

import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.WebApplicationException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

@ApplicationScoped
public class FeaturedPostService {
  @Inject AgroalDataSource database;

  @Transactional(rollbackOn = Exception.class)
  public Result setPosition(
      UUID author, UUID postId, long revision, Integer position, UUID expectedOccupantId)
      throws SQLException {
    if (position != null && (position < 1 || position > 3)) {
      throw new WebApplicationException(422);
    }
    if (position == null && expectedOccupantId != null) {
      throw new WebApplicationException(422);
    }
    try (var connection = database.getConnection()) {
      // Lock the author row before any post row so concurrent slot replacements cannot deadlock.
      lockAuthor(connection, author);
      int state = PostService.lockRevision(connection, author, postId, revision);
      var target = inspectTarget(connection, postId);
      if (state != 1 || !target.published()) {
        throw new WebApplicationException(409);
      }
      if (position == null) {
        if (target.featuredPosition() == null) {
          return new Result(postId, null, revision, List.of(new PostState(postId, null, revision)));
        }
        long nextRevision = updateFeaturedPosition(connection, postId, null, revision);
        return new Result(
            postId, null, nextRevision, List.of(new PostState(postId, null, nextRevision)));
      }
      if (position.equals(target.featuredPosition())) {
        if (expectedOccupantId != null && !expectedOccupantId.equals(postId)) {
          throw new WebApplicationException(409);
        }
        return new Result(
            postId, position, revision, List.of(new PostState(postId, position, revision)));
      }
      var occupant = lockOccupant(connection, author, position);
      if (occupant != null) {
        if (!occupant.id().equals(expectedOccupantId)) {
          throw new WebApplicationException(409);
        }
        long occupantRevision =
            updateFeaturedPosition(connection, occupant.id(), null, occupant.revision());
        long targetRevision = updateFeaturedPosition(connection, postId, position, revision);
        return new Result(
            postId,
            position,
            targetRevision,
            List.of(
                new PostState(occupant.id(), null, occupantRevision),
                new PostState(postId, position, targetRevision)));
      }
      if (expectedOccupantId != null) {
        throw new WebApplicationException(409);
      }
      long targetRevision = updateFeaturedPosition(connection, postId, position, revision);
      return new Result(
          postId,
          position,
          targetRevision,
          List.of(new PostState(postId, position, targetRevision)));
    }
  }

  private static void lockAuthor(Connection connection, UUID author) throws SQLException {
    try (var lock = connection.prepareStatement("SELECT id FROM authors WHERE id = ? FOR UPDATE")) {
      lock.setObject(1, author);
      try (var row = lock.executeQuery()) {
        if (!row.next()) {
          throw new WebApplicationException(404);
        }
      }
    }
  }

  private static TargetState inspectTarget(Connection connection, UUID postId) throws SQLException {
    try (var query =
        connection.prepareStatement(
            """
            SELECT p.featured_position, l.post_id IS NOT NULL AS published
            FROM posts p LEFT JOIN publications l ON l.post_id = p.id
            WHERE p.id = ?
            """)) {
      query.setObject(1, postId);
      try (var row = query.executeQuery()) {
        if (!row.next()) {
          throw new WebApplicationException(404);
        }
        return new TargetState(
            row.getObject("featured_position", Integer.class), row.getBoolean("published"));
      }
    }
  }

  private static Occupant lockOccupant(Connection connection, UUID author, int position)
      throws SQLException {
    try (var query =
        connection.prepareStatement(
            """
            SELECT id, revision FROM posts
            WHERE author_id = ? AND featured_position = ? AND lifecycle_state_code = 1
            FOR UPDATE
            """)) {
      query.setObject(1, author);
      query.setInt(2, position);
      try (var row = query.executeQuery()) {
        if (!row.next()) {
          return null;
        }
        return new Occupant(row.getObject("id", UUID.class), row.getLong("revision"));
      }
    }
  }

  private static long updateFeaturedPosition(
      Connection connection, UUID postId, Integer position, long currentRevision)
      throws SQLException {
    try (var update =
        connection.prepareStatement(
            """
            UPDATE posts SET featured_position = ?, updated_at = now(), revision = revision + 1
            WHERE id = ?
            """)) {
      update.setObject(1, position);
      update.setObject(2, postId);
      update.executeUpdate();
    }
    return currentRevision + 1;
  }

  private record TargetState(Integer featuredPosition, boolean published) {}

  private record Occupant(UUID id, long revision) {}

  public record PostState(UUID id, Integer featuredPosition, long revision) {}

  public record Result(
      UUID id, Integer featuredPosition, long revision, List<PostState> affected) {}
}
