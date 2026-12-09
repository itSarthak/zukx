package com.zukx.features.engagement.persistence;

import com.zukx.features.engagement.service.AccountNames;
import com.zukx.features.engagement.service.EngagementVisibility;
import jakarta.enterprise.context.ApplicationScoped;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Every query here is scoped to the account's own rows; nothing aggregates across accounts. */
@ApplicationScoped
public class BookmarkQueries {
  private static final String AVAILABLE = "(" + EngagementVisibility.ENGAGEABLE_JOINED + ")";
  private static final String SELECT =
      "SELECT b.seq, b.post_id, b.created_at, "
          + AVAILABLE
          + " AS available, pub.title, pub.summary, a.handle, p.slug, "
          + AccountNames.displayName("a")
          + " AS author_name FROM bookmarks b"
          + " JOIN posts p ON p.id = b.post_id"
          + " JOIN authors a ON a.id = p.author_id"
          + " LEFT JOIN publications pub ON pub.post_id = p.id ";

  public enum Filter {
    ALL,
    AVAILABLE,
    UNAVAILABLE
  }

  public record Row(
      long seq,
      UUID postId,
      OffsetDateTime savedAt,
      boolean available,
      String title,
      String summary,
      String handle,
      String slug,
      String authorName) {}

  public record Counts(long all, long available, long unavailable) {}

  public void save(Connection connection, UUID account, UUID post) throws SQLException {
    try (var insert =
        connection.prepareStatement(
            "INSERT INTO bookmarks (author_id, post_id) VALUES (?, ?) ON CONFLICT DO NOTHING")) {
      insert.setObject(1, account);
      insert.setObject(2, post);
      insert.executeUpdate();
    }
  }

  public void remove(Connection connection, UUID account, UUID post) throws SQLException {
    try (var delete =
        connection.prepareStatement("DELETE FROM bookmarks WHERE author_id = ? AND post_id = ?")) {
      delete.setObject(1, account);
      delete.setObject(2, post);
      delete.executeUpdate();
    }
  }

  /** Newest saved first. Fetches {@code limit + 1} so the caller can tell whether more remain. */
  public List<Row> page(
      Connection connection, UUID account, Filter filter, Long beforeSeq, int limit)
      throws SQLException {
    String where =
        "WHERE b.author_id = ?"
            + switch (filter) {
              case ALL -> "";
              case AVAILABLE -> " AND " + AVAILABLE;
              case UNAVAILABLE -> " AND NOT " + AVAILABLE;
            }
            + (beforeSeq == null ? "" : " AND b.seq < ?")
            + " ORDER BY b.seq DESC LIMIT ?";
    try (var query = connection.prepareStatement(SELECT + where)) {
      int index = 1;
      query.setObject(index++, account);
      if (beforeSeq != null) {
        query.setLong(index++, beforeSeq);
      }
      query.setInt(index, limit + 1);
      var rows = new ArrayList<Row>();
      try (var result = query.executeQuery()) {
        while (result.next()) {
          rows.add(
              new Row(
                  result.getLong("seq"),
                  result.getObject("post_id", UUID.class),
                  result.getObject("created_at", OffsetDateTime.class),
                  result.getBoolean("available"),
                  result.getString("title"),
                  result.getString("summary"),
                  result.getString("handle"),
                  result.getString("slug"),
                  result.getString("author_name")));
        }
      }
      return rows;
    }
  }

  public Counts counts(Connection connection, UUID account) throws SQLException {
    try (var query =
        connection.prepareStatement(
            "SELECT count(*), count(*) FILTER (WHERE "
                + AVAILABLE
                + ") FROM bookmarks b JOIN posts p ON p.id = b.post_id"
                + " JOIN authors a ON a.id = p.author_id"
                + " LEFT JOIN publications pub ON pub.post_id = p.id WHERE b.author_id = ?")) {
      query.setObject(1, account);
      try (var rows = query.executeQuery()) {
        rows.next();
        long all = rows.getLong(1);
        long available = rows.getLong(2);
        return new Counts(all, available, all - available);
      }
    }
  }
}
