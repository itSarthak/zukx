package com.zukx.features.engagement.persistence;

import com.zukx.features.engagement.service.AccountNames;
import com.zukx.shared.http.CursorCodec.Position;
import jakarta.enterprise.context.ApplicationScoped;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@ApplicationScoped
public class LikeQueries {
  /** Returns true when this call created the like, false when it already existed. */
  public boolean like(Connection connection, UUID post, UUID account) throws SQLException {
    try (var statement =
        connection.prepareStatement(
            "INSERT INTO post_likes (post_id, author_id) VALUES (?, ?) ON CONFLICT DO NOTHING")) {
      statement.setObject(1, post);
      statement.setObject(2, account);
      return statement.executeUpdate() == 1;
    }
  }

  /** The article's author, or null when the post does not exist. */
  public UUID postAuthor(Connection connection, UUID post) throws SQLException {
    try (var query = connection.prepareStatement("SELECT author_id FROM posts WHERE id = ?")) {
      query.setObject(1, post);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getObject(1, UUID.class) : null;
      }
    }
  }

  public record Liker(UUID id, String displayName, UUID avatarAssetId, OffsetDateTime likedAt) {}

  /** Newest first. Fetches {@code limit + 1} rows so the caller can tell whether more remain. */
  public List<Liker> likers(Connection connection, UUID post, Position after, int limit)
      throws SQLException {
    String sql =
        "SELECT l.author_id, l.created_at, "
            + AccountNames.displayName("liker")
            + " AS name, "
            + AccountNames.avatarAssetId("liker")
            + " AS avatar FROM post_likes l JOIN authors liker ON liker.id = l.author_id"
            + " WHERE l.post_id = ?"
            + (after == null ? "" : " AND (l.created_at, l.author_id) < (?, ?)")
            + " ORDER BY l.created_at DESC, l.author_id DESC LIMIT ?";
    try (var query = connection.prepareStatement(sql)) {
      int index = 1;
      query.setObject(index++, post);
      if (after != null) {
        query.setObject(index++, after.date());
        query.setObject(index++, after.id());
      }
      query.setInt(index, limit + 1);
      var result = new ArrayList<Liker>();
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          result.add(
              new Liker(
                  rows.getObject("author_id", UUID.class),
                  rows.getString("name"),
                  rows.getObject("avatar", UUID.class),
                  rows.getObject("created_at", OffsetDateTime.class)));
        }
      }
      return result;
    }
  }

  public void unlike(Connection connection, UUID post, UUID account) throws SQLException {
    run(connection, "DELETE FROM post_likes WHERE post_id = ? AND author_id = ?", post, account);
  }

  public long count(Connection connection, UUID post) throws SQLException {
    return scalar(connection, "SELECT count(*) FROM post_likes WHERE post_id = ?", post);
  }

  /** Visible comments only; removed comments are not counted. */
  public long commentCount(Connection connection, UUID post) throws SQLException {
    return scalar(
        connection, "SELECT count(*) FROM comments WHERE post_id = ? AND removed_at IS NULL", post);
  }

  public boolean liked(Connection connection, UUID post, UUID account) throws SQLException {
    return scalar(
            connection,
            "SELECT count(*) FROM post_likes WHERE post_id = ? AND author_id = ?",
            post,
            account)
        > 0;
  }

  public boolean bookmarked(Connection connection, UUID post, UUID account) throws SQLException {
    return scalar(
            connection,
            "SELECT count(*) FROM bookmarks WHERE post_id = ? AND author_id = ?",
            post,
            account)
        > 0;
  }

  private static void run(Connection connection, String sql, Object... inputs) throws SQLException {
    try (var statement = connection.prepareStatement(sql)) {
      bind(statement, inputs);
      statement.executeUpdate();
    }
  }

  private static long scalar(Connection connection, String sql, Object... inputs)
      throws SQLException {
    try (var statement = connection.prepareStatement(sql)) {
      bind(statement, inputs);
      try (var rows = statement.executeQuery()) {
        rows.next();
        return rows.getLong(1);
      }
    }
  }

  private static void bind(java.sql.PreparedStatement statement, Object[] inputs)
      throws SQLException {
    for (int i = 0; i < inputs.length; i++) {
      statement.setObject(i + 1, inputs[i]);
    }
  }
}
