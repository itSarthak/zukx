package com.zukx.features.readership;

import com.zukx.features.engagement.service.EngagementVisibility;
import jakarta.enterprise.context.ApplicationScoped;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** SQL for unique views and reads. Every statement is idempotent or monotonic. */
@ApplicationScoped
class ReadershipQueries {
  /**
   * The article's author when it is live and public, or null. One round trip answers both "may
   * anyone see this?" and "who wrote it?".
   */
  UUID engageableAuthor(Connection connection, UUID post) throws SQLException {
    try (var query =
        connection.prepareStatement(
            "SELECT p.author_id FROM posts p JOIN authors a ON a.id = p.author_id WHERE p.id = ? AND "
                + EngagementVisibility.ENGAGEABLE)) {
      query.setObject(1, post);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getObject(1, UUID.class) : null;
      }
    }
  }

  /**
   * The anonymous id a cookie-less request is counted under: the first id ever offered for this
   * fingerprint today. Old aliases are dropped whenever a new one is written.
   */
  UUID aliasFor(Connection connection, String fingerprint, UUID candidate) throws SQLException {
    try (var insert =
        connection.prepareStatement(
            """
            INSERT INTO visitor_aliases (fingerprint, visitor_id) VALUES (?, ?)
            ON CONFLICT (fingerprint) DO NOTHING
            """)) {
      insert.setString(1, fingerprint);
      insert.setObject(2, candidate);
      if (insert.executeUpdate() == 1) {
        try (var prune =
            connection.prepareStatement(
                "DELETE FROM visitor_aliases WHERE created_at < now() - interval '2 days'")) {
          prune.executeUpdate();
        }
        return candidate;
      }
    }
    try (var query =
        connection.prepareStatement(
            "SELECT visitor_id FROM visitor_aliases WHERE fingerprint = ?")) {
      query.setString(1, fingerprint);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getObject(1, UUID.class) : candidate;
      }
    }
  }

  /**
   * Records one visit. A visitor's first visit also raises the cached counter, in the same
   * statement and last in the transaction, so the shared counter row is locked as briefly as
   * possible. True only for the visitor's first visit to this post.
   */
  boolean recordView(Connection connection, UUID post, String visitor, String type)
      throws SQLException {
    try (var query =
        connection.prepareStatement(
            """
            WITH v AS (
              INSERT INTO post_views (post_id, visitor_id, visitor_type) VALUES (?, ?, ?)
              ON CONFLICT (post_id, visitor_id)
              DO UPDATE SET last_viewed_at = now(), view_count = post_views.view_count + 1
              RETURNING (xmax = 0) AS inserted)
            INSERT INTO post_stats (post_id, unique_views) SELECT ?, 1 FROM v WHERE inserted
            ON CONFLICT (post_id) DO UPDATE SET unique_views = post_stats.unique_views + 1
            """)) {
      query.setObject(1, post);
      query.setString(2, visitor);
      query.setString(3, type);
      query.setObject(4, post);
      return query.executeUpdate() == 1;
    }
  }

  /**
   * Makes sure one visitor has a view row without touching their visit count, raising the cached
   * counter when it had to add one. True if it added one.
   */
  boolean ensureView(Connection connection, UUID post, String visitor, String type)
      throws SQLException {
    try (var query =
        connection.prepareStatement(
            """
            WITH v AS (
              INSERT INTO post_views (post_id, visitor_id, visitor_type) VALUES (?, ?, ?)
              ON CONFLICT (post_id, visitor_id) DO NOTHING RETURNING 1)
            INSERT INTO post_stats (post_id, unique_views) SELECT ?, 1 FROM v
            ON CONFLICT (post_id) DO UPDATE SET unique_views = post_stats.unique_views + 1
            """)) {
      query.setObject(1, post);
      query.setString(2, visitor);
      query.setString(3, type);
      query.setObject(4, post);
      return query.executeUpdate() == 1;
    }
  }

  void addViews(Connection connection, UUID post, int delta) throws SQLException {
    bump(connection, post, "unique_views", delta);
  }

  void addReads(Connection connection, UUID post, int delta) throws SQLException {
    bump(connection, post, "reads", delta);
  }

  private void bump(Connection connection, UUID post, String column, int delta)
      throws SQLException {
    // The column name is one of two constants above, never input.
    try (var query =
        connection.prepareStatement(
            "INSERT INTO post_stats (post_id, "
                + column
                + ") VALUES (?, GREATEST(?, 0)) ON CONFLICT (post_id) DO UPDATE SET "
                + column
                + " = GREATEST(post_stats."
                + column
                + " + ?, 0)")) {
      query.setObject(1, post);
      query.setInt(2, delta);
      query.setInt(3, delta);
      query.executeUpdate();
    }
  }

  /** The cached counters of an article; zeros when nobody has visited yet. */
  ReadershipCaches.Counts counts(Connection connection, UUID post) throws SQLException {
    try (var query =
        connection.prepareStatement(
            "SELECT unique_views, reads FROM post_stats WHERE post_id = ?")) {
      query.setObject(1, post);
      try (var rows = query.executeQuery()) {
        return rows.next()
            ? new ReadershipCaches.Counts(rows.getLong(1), rows.getLong(2))
            : new ReadershipCaches.Counts(0, 0);
      }
    }
  }

  /** One visitor's row after a batch of progress was added. */
  record Written(UUID post, String visitor, boolean read, int scroll, int seconds) {}

  /**
   * Adds a batch of buffered progress in one statement. Scroll only rises and active time only adds
   * up. The clock-based limits were already applied in memory, when each ping arrived.
   */
  List<Written> writeProgress(Connection connection, List<ProgressBuffer.Pending> batch)
      throws SQLException {
    try (var query =
        connection.prepareStatement(
            """
            INSERT INTO post_engagement (post_id, visitor_id, max_scroll_percent, active_seconds)
            SELECT u.p, u.v, u.s::smallint, u.d
            FROM unnest(?::uuid[], ?::text[], ?::int[], ?::int[]) AS u(p, v, s, d)
            ON CONFLICT (post_id, visitor_id) DO UPDATE SET
              last_pinged_at = now(),
              max_scroll_percent = GREATEST(post_engagement.max_scroll_percent, EXCLUDED.max_scroll_percent),
              active_seconds = post_engagement.active_seconds + EXCLUDED.active_seconds
            RETURNING post_id, visitor_id, is_read, max_scroll_percent, active_seconds
            """)) {
      query.setArray(
          1, connection.createArrayOf("uuid", batch.stream().map(b -> b.key().post()).toArray()));
      query.setArray(
          2,
          connection.createArrayOf("text", batch.stream().map(b -> b.key().visitor()).toArray()));
      query.setArray(
          3,
          connection.createArrayOf(
              "int4", batch.stream().map(ProgressBuffer.Pending::scroll).toArray()));
      query.setArray(
          4,
          connection.createArrayOf(
              "int4", batch.stream().map(ProgressBuffer.Pending::seconds).toArray()));
      List<Written> written = new ArrayList<>();
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          written.add(
              new Written(
                  rows.getObject(1, UUID.class),
                  rows.getString(2),
                  rows.getBoolean(3),
                  rows.getInt(4),
                  rows.getInt(5)));
        }
      }
      return written;
    }
  }

  /**
   * Makes sure each of these visitors has a view row (a visitor who reads has viewed). Returns how
   * many rows were really added per article, so the cached counter can be raised by exactly that.
   */
  Map<UUID, Integer> ensureViews(Connection connection, List<ProgressBuffer.Pending> batch)
      throws SQLException {
    try (var query =
        connection.prepareStatement(
            """
            WITH v AS (
              INSERT INTO post_views (post_id, visitor_id, visitor_type)
              SELECT u.p, u.v, u.t FROM unnest(?::uuid[], ?::text[], ?::text[]) AS u(p, v, t)
              ON CONFLICT (post_id, visitor_id) DO NOTHING RETURNING post_id)
            SELECT post_id, count(*) FROM v GROUP BY post_id
            """)) {
      query.setArray(
          1, connection.createArrayOf("uuid", batch.stream().map(b -> b.key().post()).toArray()));
      query.setArray(
          2,
          connection.createArrayOf("text", batch.stream().map(b -> b.key().visitor()).toArray()));
      query.setArray(
          3,
          connection.createArrayOf(
              "text", batch.stream().map(ProgressBuffer.Pending::type).toArray()));
      return perPost(query);
    }
  }

  /** Flips is_read, once, for these visitors. Returns how many really flipped per article. */
  Map<UUID, Integer> markReads(Connection connection, List<ProgressBuffer.Key> keys)
      throws SQLException {
    try (var query =
        connection.prepareStatement(
            """
            WITH f AS (
              UPDATE post_engagement e SET is_read = true, read_at = now()
              FROM unnest(?::uuid[], ?::text[]) AS u(p, v)
              WHERE e.post_id = u.p AND e.visitor_id = u.v AND NOT e.is_read
              RETURNING e.post_id)
            SELECT post_id, count(*) FROM f GROUP BY post_id
            """)) {
      query.setArray(
          1,
          connection.createArrayOf("uuid", keys.stream().map(ProgressBuffer.Key::post).toArray()));
      query.setArray(
          2,
          connection.createArrayOf(
              "text", keys.stream().map(ProgressBuffer.Key::visitor).toArray()));
      return perPost(query);
    }
  }

  /** Raises a cached counter by a different amount for each article, in one statement. */
  void bumpStats(Connection connection, String column, Map<UUID, Integer> byPost)
      throws SQLException {
    if (byPost.isEmpty()) {
      return;
    }
    if (!column.equals("unique_views") && !column.equals("reads")) {
      throw new IllegalArgumentException(column);
    }
    try (var query =
        connection.prepareStatement(
            "INSERT INTO post_stats (post_id, "
                + column
                + ") SELECT u.p, u.n FROM unnest(?::uuid[], ?::int[]) AS u(p, n)"
                + " ON CONFLICT (post_id) DO UPDATE SET "
                + column
                + " = post_stats."
                + column
                + " + EXCLUDED."
                + column)) {
      query.setArray(1, connection.createArrayOf("uuid", byPost.keySet().toArray()));
      query.setArray(2, connection.createArrayOf("int4", byPost.values().toArray()));
      query.executeUpdate();
    }
  }

  private static Map<UUID, Integer> perPost(java.sql.PreparedStatement query) throws SQLException {
    Map<UUID, Integer> counts = new HashMap<>();
    try (var rows = query.executeQuery()) {
      while (rows.next()) {
        counts.put(rows.getObject(1, UUID.class), rows.getInt(2));
      }
    }
    return counts;
  }

  /** Words in the published text blocks (headings and paragraphs). */
  int wordCount(Connection connection, UUID post) throws SQLException {
    try (var query =
        connection.prepareStatement(
            """
            SELECT coalesce(sum(cardinality(regexp_split_to_array(btrim(b ->> 'text'), '\\s+'))), 0)
            FROM publications l, jsonb_array_elements(l.blocks) b
            WHERE l.post_id = ? AND jsonb_typeof(b -> 'text') = 'string' AND btrim(b ->> 'text') <> ''
            """)) {
      query.setObject(1, post);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  /** Flips is_read once, permanently. True only for the call that flipped it. */
  boolean markRead(Connection connection, UUID post, String visitor) throws SQLException {
    try (var query =
        connection.prepareStatement(
            """
            UPDATE post_engagement SET is_read = true, read_at = now()
            WHERE post_id = ? AND visitor_id = ? AND NOT is_read
            """)) {
      query.setObject(1, post);
      query.setString(2, visitor);
      return query.executeUpdate() == 1;
    }
  }

  /**
   * Moves an anonymous visitor's rows to their account after sign-in, so one person is not counted
   * twice. Where the account already has a row for the same post the anonymous row is dropped and
   * the cached counters are corrected.
   */
  void mergeAnonymous(Connection connection, String anon, String account) throws SQLException {
    try (var move =
        connection.prepareStatement(
            """
            UPDATE post_views v SET visitor_id = ?, visitor_type = 'user'
            WHERE v.visitor_id = ? AND NOT EXISTS (
              SELECT 1 FROM post_views p WHERE p.post_id = v.post_id AND p.visitor_id = ?)
            """)) {
      move.setString(1, account);
      move.setString(2, anon);
      move.setString(3, account);
      move.executeUpdate();
    }
    List<UUID> duplicated = new ArrayList<>();
    try (var drop =
        connection.prepareStatement(
            "DELETE FROM post_views WHERE visitor_id = ? RETURNING post_id")) {
      drop.setString(1, anon);
      try (var rows = drop.executeQuery()) {
        while (rows.next()) {
          duplicated.add(rows.getObject(1, UUID.class));
        }
      }
    }
    for (UUID post : duplicated) {
      addViews(connection, post, -1);
    }

    try (var move =
        connection.prepareStatement(
            """
            UPDATE post_engagement v SET visitor_id = ?
            WHERE v.visitor_id = ? AND NOT EXISTS (
              SELECT 1 FROM post_engagement p WHERE p.post_id = v.post_id AND p.visitor_id = ?)
            """)) {
      move.setString(1, account);
      move.setString(2, anon);
      move.setString(3, account);
      move.executeUpdate();
    }
    List<UUID> readDuplicates = new ArrayList<>();
    try (var drop =
        connection.prepareStatement(
            "DELETE FROM post_engagement WHERE visitor_id = ? RETURNING post_id, is_read")) {
      drop.setString(1, anon);
      try (var rows = drop.executeQuery()) {
        while (rows.next()) {
          if (rows.getBoolean(2)) {
            readDuplicates.add(rows.getObject(1, UUID.class));
          }
        }
      }
    }
    for (UUID post : readDuplicates) {
      // The anonymous read carries over when the account had not read it; otherwise it was a
      // second read by the same person, so take it back out of the counter.
      if (!markRead(connection, post, account)) {
        addReads(connection, post, -1);
      }
    }
  }
}
