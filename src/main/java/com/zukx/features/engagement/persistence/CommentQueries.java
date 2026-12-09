package com.zukx.features.engagement.persistence;

import com.zukx.features.engagement.service.AccountNames;
import com.zukx.shared.http.CursorCodec.Position;
import jakarta.enterprise.context.ApplicationScoped;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** SQL for comments: keyset paging, batched per-page counts, the ancestor chain, and writes. */
@ApplicationScoped
public class CommentQueries {
  private static final String SELECT =
      "SELECT c.id, c.post_id, c.parent_id, c.author_id, "
          + AccountNames.displayName("a")
          + " AS display_name, "
          + AccountNames.avatarAssetId("a")
          + " AS avatar_asset_id, (c.author_id = p.author_id) AS article_author, c.body,"
          + " c.created_at, (c.removed_at IS NOT NULL) AS removed"
          + " FROM comments c JOIN authors a ON a.id = c.author_id"
          + " JOIN posts p ON p.id = c.post_id ";

  public record Row(
      UUID id,
      UUID postId,
      UUID parentId,
      UUID authorId,
      String displayName,
      UUID avatarAssetId,
      boolean articleAuthor,
      String body,
      OffsetDateTime createdAt,
      boolean removed) {}

  public record Stored(UUID postId, UUID authorId, byte[] fingerprint) {}

  /** {@code previous} is the sibling just before this node, or null when it is the first. */
  public record PathNode(UUID id, UUID parentId, OffsetDateTime createdAt, Position previous) {}

  /** One page, oldest first; fetches {@code limit + 1} rows so the caller can detect more. */
  public List<Row> page(Connection connection, UUID post, UUID parent, Position after, int limit)
      throws SQLException {
    String where =
        "WHERE c.post_id = ? AND "
            + (parent == null ? "c.parent_id IS NULL" : "c.parent_id = ?")
            + (after == null ? "" : " AND (c.created_at, c.id) > (?, ?)")
            + " ORDER BY c.created_at, c.id LIMIT ?";
    try (var query = connection.prepareStatement(SELECT + where)) {
      int index = 1;
      query.setObject(index++, post);
      if (parent != null) {
        query.setObject(index++, parent);
      }
      if (after != null) {
        query.setObject(index++, after.date());
        query.setObject(index++, after.id());
      }
      query.setInt(index, limit + 1);
      return rows(query);
    }
  }

  public Optional<Row> find(Connection connection, UUID post, UUID id) throws SQLException {
    try (var query = connection.prepareStatement(SELECT + "WHERE c.post_id = ? AND c.id = ?")) {
      query.setObject(1, post);
      query.setObject(2, id);
      return rows(query).stream().findFirst();
    }
  }

  public Optional<Stored> stored(Connection connection, UUID id) throws SQLException {
    try (var query =
        connection.prepareStatement(
            "SELECT post_id, author_id, request_fingerprint FROM comments WHERE id = ?")) {
      query.setObject(1, id);
      try (var rows = query.executeQuery()) {
        return rows.next()
            ? Optional.of(
                new Stored(
                    rows.getObject(1, UUID.class), rows.getObject(2, UUID.class), rows.getBytes(3)))
            : Optional.empty();
      }
    }
  }

  public boolean exists(Connection connection, UUID post, UUID id) throws SQLException {
    try (var query =
        connection.prepareStatement("SELECT 1 FROM comments WHERE post_id = ? AND id = ?")) {
      query.setObject(1, post);
      query.setObject(2, id);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  /** Inserts the comment; returns false when the id is already taken. */
  public boolean insert(
      Connection connection,
      UUID id,
      UUID post,
      UUID author,
      UUID parent,
      String body,
      byte[] fingerprint)
      throws SQLException {
    try (var insert =
        connection.prepareStatement(
            "INSERT INTO comments (id, post_id, author_id, parent_id, body, request_fingerprint)"
                + " VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING")) {
      insert.setObject(1, id);
      insert.setObject(2, post);
      insert.setObject(3, author);
      insert.setObject(4, parent);
      insert.setString(5, body);
      insert.setBytes(6, fingerprint);
      return insert.executeUpdate() == 1;
    }
  }

  /** Soft delete by the owner. Idempotent; returns false when no such owned comment exists. */
  public boolean remove(Connection connection, UUID post, UUID id, UUID owner) throws SQLException {
    try (var update =
        connection.prepareStatement(
            "UPDATE comments SET removed_at = coalesce(removed_at, now()), body = ''"
                + " WHERE id = ? AND post_id = ? AND author_id = ?")) {
      update.setObject(1, id);
      update.setObject(2, post);
      update.setObject(3, owner);
      return update.executeUpdate() == 1;
    }
  }

  public Map<UUID, Long> replyCounts(Connection connection, UUID post, Collection<UUID> ids)
      throws SQLException {
    return grouped(
        connection,
        "SELECT parent_id, count(*) FROM comments WHERE post_id = ? AND parent_id = ANY(?)"
            + " GROUP BY parent_id",
        post,
        ids);
  }

  public Map<UUID, Long> likeCounts(Connection connection, UUID post, Collection<UUID> ids)
      throws SQLException {
    return grouped(
        connection,
        "SELECT comment_id, count(*) FROM comment_likes WHERE post_id = ? AND comment_id = ANY(?)"
            + " GROUP BY comment_id",
        post,
        ids);
  }

  public Set<UUID> likedBy(Connection connection, Collection<UUID> ids, UUID viewer)
      throws SQLException {
    var liked = new HashSet<UUID>();
    if (ids.isEmpty()) {
      return liked;
    }
    try (var query =
        connection.prepareStatement(
            "SELECT comment_id FROM comment_likes WHERE author_id = ? AND comment_id = ANY(?)")) {
      query.setObject(1, viewer);
      query.setArray(2, connection.createArrayOf("uuid", ids.toArray()));
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          liked.add(rows.getObject(1, UUID.class));
        }
      }
    }
    return liked;
  }

  /** Returns true when this call created the like, false when it already existed. */
  public boolean like(Connection connection, UUID post, UUID comment, UUID account)
      throws SQLException {
    try (var insert =
        connection.prepareStatement(
            "INSERT INTO comment_likes (comment_id, author_id, post_id) VALUES (?, ?, ?)"
                + " ON CONFLICT DO NOTHING")) {
      insert.setObject(1, comment);
      insert.setObject(2, account);
      insert.setObject(3, post);
      return insert.executeUpdate() == 1;
    }
  }

  public void unlike(Connection connection, UUID comment, UUID account) throws SQLException {
    try (var delete =
        connection.prepareStatement(
            "DELETE FROM comment_likes WHERE comment_id = ? AND author_id = ?")) {
      delete.setObject(1, comment);
      delete.setObject(2, account);
      delete.executeUpdate();
    }
  }

  public long likeCount(Connection connection, UUID comment) throws SQLException {
    try (var query =
        connection.prepareStatement("SELECT count(*) FROM comment_likes WHERE comment_id = ?")) {
      query.setObject(1, comment);
      try (var rows = query.executeQuery()) {
        rows.next();
        return rows.getLong(1);
      }
    }
  }

  /**
   * The chain from the root comment down to {@code id}, inclusive, each with the sibling just
   * before it in oldest-first order. One round trip however deep the thread is; the sibling lookups
   * are index probes on the same keys the comment pages use.
   */
  public List<PathNode> path(Connection connection, UUID post, UUID id) throws SQLException {
    try (var query =
        connection.prepareStatement(
            """
            WITH RECURSIVE chain AS (
              SELECT id, parent_id, created_at, 0 AS depth FROM comments
              WHERE post_id = ? AND id = ?
              UNION ALL
              SELECT c.id, c.parent_id, c.created_at, chain.depth + 1
              FROM comments c JOIN chain ON c.id = chain.parent_id WHERE c.post_id = ?
            )
            SELECT ch.id, ch.parent_id, ch.created_at,
                   coalesce(r.created_at, k.created_at), coalesce(r.id, k.id)
            FROM chain ch
            LEFT JOIN LATERAL (
              SELECT s.created_at, s.id FROM comments s
              WHERE ch.parent_id IS NULL AND s.post_id = ? AND s.parent_id IS NULL
                AND (s.created_at, s.id) < (ch.created_at, ch.id)
              ORDER BY s.created_at DESC, s.id DESC LIMIT 1) r ON true
            LEFT JOIN LATERAL (
              SELECT s.created_at, s.id FROM comments s
              WHERE ch.parent_id IS NOT NULL AND s.post_id = ? AND s.parent_id = ch.parent_id
                AND (s.created_at, s.id) < (ch.created_at, ch.id)
              ORDER BY s.created_at DESC, s.id DESC LIMIT 1) k ON true
            ORDER BY ch.depth DESC
            """)) {
      query.setObject(1, post);
      query.setObject(2, id);
      query.setObject(3, post);
      query.setObject(4, post);
      query.setObject(5, post);
      var nodes = new ArrayList<PathNode>();
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          var before = rows.getObject(4, OffsetDateTime.class);
          nodes.add(
              new PathNode(
                  rows.getObject(1, UUID.class),
                  rows.getObject(2, UUID.class),
                  rows.getObject(3, OffsetDateTime.class),
                  before == null ? null : new Position(before, rows.getObject(5, UUID.class))));
        }
      }
      return nodes;
    }
  }

  private static Map<UUID, Long> grouped(
      Connection connection, String sql, UUID post, Collection<UUID> ids) throws SQLException {
    var counts = new HashMap<UUID, Long>();
    if (ids.isEmpty()) {
      return counts;
    }
    try (var query = connection.prepareStatement(sql)) {
      query.setObject(1, post);
      query.setArray(2, connection.createArrayOf("uuid", ids.toArray()));
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          counts.put(rows.getObject(1, UUID.class), rows.getLong(2));
        }
      }
    }
    return counts;
  }

  private static List<Row> rows(PreparedStatement query) throws SQLException {
    var result = new ArrayList<Row>();
    try (var rows = query.executeQuery()) {
      while (rows.next()) {
        result.add(
            new Row(
                rows.getObject("id", UUID.class),
                rows.getObject("post_id", UUID.class),
                rows.getObject("parent_id", UUID.class),
                rows.getObject("author_id", UUID.class),
                rows.getString("display_name"),
                rows.getObject("avatar_asset_id", UUID.class),
                rows.getBoolean("article_author"),
                rows.getString("body"),
                rows.getObject("created_at", OffsetDateTime.class),
                rows.getBoolean("removed")));
      }
    }
    return result;
  }
}
