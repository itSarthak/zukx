package com.zukx.features.engagement.persistence;

import com.zukx.features.engagement.live.RealtimeSettings;
import com.zukx.features.engagement.service.AccountNames;
import com.zukx.features.engagement.service.EngagementVisibility;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@ApplicationScoped
public class NotificationQueries {
  @Inject RealtimeSettings realtime;

  /**
   * A notification is available only while its comment (if it has one) is live and its article is
   * engageable. An article like has no comment, so {@code c} is NULL and counts as live. {@code p}
   * is the article, {@code a} its author; the actor is joined as {@code actor}.
   */
  private static final String SELECT =
      "SELECT n.id, n.seq, n.kind_code, n.created_at, n.read_at, n.comment_id,"
          + " (c.removed_at IS NULL AND "
          + EngagementVisibility.ENGAGEABLE_JOINED
          + ") AS available, c.body, pub.title, a.handle, p.slug, n.actor_id, "
          + AccountNames.displayName("actor")
          + " AS actor_name, "
          + AccountNames.avatarAssetId("actor")
          + " AS actor_avatar_asset_id FROM notifications n"
          + " LEFT JOIN comments c ON c.id = n.comment_id"
          + " JOIN posts p ON p.id = n.post_id"
          + " JOIN authors a ON a.id = p.author_id"
          + " JOIN authors actor ON actor.id = n.actor_id"
          + " LEFT JOIN publications pub ON pub.post_id = p.id ";

  public record Row(
      UUID id,
      long seq,
      int kind,
      OffsetDateTime createdAt,
      boolean read,
      UUID commentId,
      boolean available,
      String body,
      String title,
      String handle,
      String slug,
      UUID actorId,
      String actorName,
      UUID actorAvatarAssetId) {}

  public record Counts(long unread, long all) {}

  public UUID postAuthor(Connection connection, UUID post) throws SQLException {
    return single(connection, "SELECT author_id FROM posts WHERE id = ?", post);
  }

  public UUID commentAuthor(Connection connection, UUID post, UUID comment) throws SQLException {
    try (var query =
        connection.prepareStatement(
            "SELECT author_id FROM comments WHERE post_id = ? AND id = ?")) {
      query.setObject(1, post);
      query.setObject(2, comment);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getObject(1, UUID.class) : null;
      }
    }
  }

  /**
   * Inserts the inbox item and its outbox row. A repeat of the same event (same comment, or the
   * same actor liking the same target again) hits a unique index and is a no-op. {@code comment} is
   * null only for an article like. Returns the new notification's id, or null when nothing was
   * created.
   *
   * <p>The outbox row is not due for a moment ({@code zukx.realtime.grace}): the sender announces a
   * fresh notification straight after commit, and the grace keeps a recovery sweep from racing it.
   */
  public UUID insertWithOutbox(
      Connection connection, UUID recipient, UUID actor, int kind, UUID post, UUID comment)
      throws SQLException {
    UUID id = UUID.randomUUID();
    try (var insert =
        connection.prepareStatement(
            "INSERT INTO notifications (id, recipient_id, actor_id, kind_code, post_id, comment_id)"
                + " VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING")) {
      insert.setObject(1, id);
      insert.setObject(2, recipient);
      insert.setObject(3, actor);
      insert.setInt(4, kind);
      insert.setObject(5, post);
      if (comment == null) {
        insert.setNull(6, java.sql.Types.OTHER);
      } else {
        insert.setObject(6, comment);
      }
      if (insert.executeUpdate() == 0) {
        return null;
      }
    }
    try (var outbox =
        connection.prepareStatement(
            "INSERT INTO notification_outbox (notification_id, next_attempt_at)"
                + " VALUES (?, now() + make_interval(secs => ?))")) {
      outbox.setObject(1, id);
      outbox.setDouble(2, realtime.grace().toMillis() / 1000.0);
      outbox.executeUpdate();
    }
    return id;
  }

  /**
   * The article author's id when they opted into live like toasts and the liker is someone else,
   * otherwise null.
   */
  public UUID likeToastAuthor(Connection connection, UUID post, UUID liker) throws SQLException {
    try (var query =
        connection.prepareStatement(
            "SELECT a.id FROM posts p JOIN authors a ON a.id = p.author_id"
                + " WHERE p.id = ? AND a.live_activity_toasts AND a.id <> ?")) {
      query.setObject(1, post);
      query.setObject(2, liker);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getObject(1, UUID.class) : null;
      }
    }
  }

  /** Newest first. Fetches {@code limit + 1} so the caller can tell whether more remain. */
  public List<Row> page(
      Connection connection, UUID recipient, boolean unreadOnly, Long beforeSeq, int limit)
      throws SQLException {
    String where =
        "WHERE n.recipient_id = ?"
            + (unreadOnly ? " AND n.read_at IS NULL" : "")
            + (beforeSeq == null ? "" : " AND n.seq < ?")
            + " ORDER BY n.seq DESC LIMIT ?";
    try (var query = connection.prepareStatement(SELECT + where)) {
      int index = 1;
      query.setObject(index++, recipient);
      if (beforeSeq != null) {
        query.setLong(index++, beforeSeq);
      }
      query.setInt(index, limit + 1);
      return rows(query);
    }
  }

  public Optional<Row> find(Connection connection, UUID recipient, UUID id) throws SQLException {
    try (var query =
        connection.prepareStatement(SELECT + "WHERE n.recipient_id = ? AND n.id = ?")) {
      query.setObject(1, recipient);
      query.setObject(2, id);
      return rows(query).stream().findFirst();
    }
  }

  public Counts counts(Connection connection, UUID recipient) throws SQLException {
    try (var query =
        connection.prepareStatement(
            "SELECT count(*) FILTER (WHERE read_at IS NULL), count(*)"
                + " FROM notifications WHERE recipient_id = ?")) {
      query.setObject(1, recipient);
      try (var rows = query.executeQuery()) {
        rows.next();
        return new Counts(rows.getLong(1), rows.getLong(2));
      }
    }
  }

  public long newestSeq(Connection connection, UUID recipient) throws SQLException {
    try (var query =
        connection.prepareStatement(
            "SELECT coalesce(max(seq), 0) FROM notifications WHERE recipient_id = ?")) {
      query.setObject(1, recipient);
      try (var rows = query.executeQuery()) {
        rows.next();
        return rows.getLong(1);
      }
    }
  }

  public boolean markRead(Connection connection, UUID recipient, UUID id) throws SQLException {
    try (var update =
        connection.prepareStatement(
            "UPDATE notifications SET read_at = coalesce(read_at, now())"
                + " WHERE recipient_id = ? AND id = ?")) {
      update.setObject(1, recipient);
      update.setObject(2, id);
      return update.executeUpdate() == 1;
    }
  }

  public int markThrough(Connection connection, UUID recipient, long seq) throws SQLException {
    try (var update =
        connection.prepareStatement(
            "UPDATE notifications SET read_at = now()"
                + " WHERE recipient_id = ? AND seq <= ? AND read_at IS NULL")) {
      update.setObject(1, recipient);
      update.setLong(2, seq);
      return update.executeUpdate();
    }
  }

  private static UUID single(Connection connection, String sql, UUID id) throws SQLException {
    try (var query = connection.prepareStatement(sql)) {
      query.setObject(1, id);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getObject(1, UUID.class) : null;
      }
    }
  }

  private static List<Row> rows(java.sql.PreparedStatement query) throws SQLException {
    var result = new ArrayList<Row>();
    try (var rows = query.executeQuery()) {
      while (rows.next()) {
        result.add(
            new Row(
                rows.getObject("id", UUID.class),
                rows.getLong("seq"),
                rows.getInt("kind_code"),
                rows.getObject("created_at", OffsetDateTime.class),
                rows.getObject("read_at") != null,
                rows.getObject("comment_id", UUID.class),
                rows.getBoolean("available"),
                rows.getString("body"),
                rows.getString("title"),
                rows.getString("handle"),
                rows.getString("slug"),
                rows.getObject("actor_id", UUID.class),
                rows.getString("actor_name"),
                rows.getObject("actor_avatar_asset_id", UUID.class)));
      }
    }
    return result;
  }
}
