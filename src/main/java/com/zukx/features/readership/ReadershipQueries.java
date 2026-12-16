package com.zukx.features.readership;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.features.engagement.service.EngagementVisibility;
import com.zukx.features.publishing.ReadTime;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@ApplicationScoped
class ReadershipQueries {
  @Inject ObjectMapper json;

  ReadershipCaches.Gate gate(Connection connection, UUID post) throws SQLException {
    try (var query =
        connection.prepareStatement(
            """
            SELECT p.author_id, pub.read_seconds, CASE WHEN pub.read_seconds IS NULL THEN pub.blocks END
            FROM posts p JOIN authors a ON a.id = p.author_id
            JOIN publications pub ON pub.post_id = p.id AND pub.author_id = p.author_id
            WHERE p.id = ? AND
            """
                + EngagementVisibility.ENGAGEABLE_JOINED)) {
      query.setObject(1, post);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return new ReadershipCaches.Gate(null, 0);
        }
        Integer seconds = rows.getObject(2, Integer.class);
        return new ReadershipCaches.Gate(
            rows.getObject(1, UUID.class),
            seconds == null ? ReadTime.seconds(json.readTree(rows.getString(3))) : seconds);
      }
    } catch (IOException invalidBlocks) {
      throw new SQLException("Could not read published blocks", invalidBlocks);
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

  // Write the view before engagement, then update the shared counters.
  boolean recordRead(
      Connection connection, UUID post, String visitor, String type, int scroll, int seconds)
      throws SQLException {
    try (var query =
        connection.prepareStatement(
            """
        WITH v AS (
          INSERT INTO post_views (post_id, visitor_id, visitor_type) VALUES (?, ?, ?)
          ON CONFLICT (post_id, visitor_id) DO NOTHING RETURNING 1
        ), r AS (
          INSERT INTO post_engagement
              (post_id, visitor_id, max_scroll_percent, active_seconds, is_read, read_at)
          SELECT ?, ?, ?, ?, true, now() FROM (SELECT count(*) FROM v) viewed
          ON CONFLICT (post_id, visitor_id) DO UPDATE SET is_read = true,
            read_at = EXCLUDED.read_at, max_scroll_percent = EXCLUDED.max_scroll_percent,
            active_seconds = EXCLUDED.active_seconds
          WHERE NOT post_engagement.is_read
          RETURNING 1
        )
        INSERT INTO post_stats (post_id, unique_views, reads)
        SELECT ?, (SELECT count(*) FROM v), (SELECT count(*) FROM r)
        WHERE EXISTS (SELECT 1 FROM v) OR EXISTS (SELECT 1 FROM r)
        ON CONFLICT (post_id) DO UPDATE SET
          unique_views = post_stats.unique_views + EXCLUDED.unique_views,
          reads = post_stats.reads + EXCLUDED.reads
        """)) {
      query.setObject(1, post);
      query.setString(2, visitor);
      query.setString(3, type);
      query.setObject(4, post);
      query.setString(5, visitor);
      query.setInt(6, scroll);
      query.setInt(7, seconds);
      query.setObject(8, post);
      return query.executeUpdate() == 1;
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

  void lockAccount(Connection connection, UUID account) throws SQLException {
    try (var lock =
        connection.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")) {
      lock.setString(1, account.toString());
      lock.execute();
    }
  }

  // Keep the same lock order as a read. Deltas compare moved reads to the prior account rows.
  List<UUID> mergeAnonymous(Connection connection, UUID guest, UUID account) throws SQLException {
    lockAccount(connection, account);
    String anon = "a_" + guest;
    String user = "u_" + account;
    try (var merge =
        connection.prepareStatement(
            """
        WITH removed_views AS (
          DELETE FROM post_views WHERE visitor_id = ?
          RETURNING post_id, first_viewed_at, last_viewed_at, view_count
        ), moved_views AS (
          INSERT INTO post_views (post_id, visitor_id, visitor_type, first_viewed_at, last_viewed_at, view_count)
          SELECT v.post_id, ?, 'user', v.first_viewed_at, v.last_viewed_at, v.view_count
          FROM removed_views v JOIN posts p ON p.id = v.post_id
          WHERE p.author_id <> ?
          ON CONFLICT (post_id, visitor_id) DO NOTHING RETURNING post_id
        ), removed_reads AS (
          DELETE FROM post_engagement WHERE visitor_id = ?
            AND (SELECT count(*) FROM moved_views) >= 0
          RETURNING post_id, max_scroll_percent, active_seconds, is_read, read_at
        ), moved_reads AS (
          INSERT INTO post_engagement
              (post_id, visitor_id, max_scroll_percent, active_seconds, is_read, read_at)
          SELECT r.post_id, ?, r.max_scroll_percent, r.active_seconds, r.is_read, r.read_at
          FROM removed_reads r JOIN posts p ON p.id = r.post_id
          WHERE p.author_id <> ?
          ON CONFLICT (post_id, visitor_id) DO UPDATE SET
            is_read = post_engagement.is_read OR EXCLUDED.is_read,
            read_at = LEAST(post_engagement.read_at, EXCLUDED.read_at),
            max_scroll_percent = GREATEST(post_engagement.max_scroll_percent, EXCLUDED.max_scroll_percent),
            active_seconds = GREATEST(post_engagement.active_seconds, EXCLUDED.active_seconds)
          RETURNING post_id, is_read
        ), deltas AS (
          SELECT post_id, sum(views) AS views, sum(reads) AS reads FROM (
            SELECT post_id, -1 AS views, 0 AS reads FROM removed_views
            UNION ALL SELECT post_id, 1, 0 FROM moved_views
            UNION ALL SELECT post_id, 0, -1 FROM removed_reads WHERE is_read
            UNION ALL SELECT m.post_id, 0, 1 FROM moved_reads m
              WHERE m.is_read AND NOT EXISTS (
                SELECT 1 FROM post_engagement e
                WHERE e.post_id = m.post_id AND e.visitor_id = ? AND e.is_read)
          ) changes GROUP BY post_id HAVING sum(views) <> 0 OR sum(reads) <> 0
        ), locked AS (
          SELECT s.post_id, d.views, d.reads FROM post_stats s JOIN deltas d USING (post_id)
          ORDER BY s.post_id FOR UPDATE OF s
        )
        UPDATE post_stats s SET unique_views = s.unique_views + l.views, reads = s.reads + l.reads
        FROM locked l WHERE s.post_id = l.post_id RETURNING s.post_id
        """)) {
      merge.setString(1, anon);
      merge.setString(2, user);
      merge.setObject(3, account);
      merge.setString(4, anon);
      merge.setString(5, user);
      merge.setObject(6, account);
      merge.setString(7, user);
      List<UUID> changed = new ArrayList<>();
      try (var rows = merge.executeQuery()) {
        while (rows.next()) {
          changed.add(rows.getObject(1, UUID.class));
        }
      }
      return changed;
    }
  }
}
