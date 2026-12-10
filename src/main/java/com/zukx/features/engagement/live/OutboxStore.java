package com.zukx.features.engagement.live;

import com.zukx.features.engagement.service.EngagementVisibility;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Reads and writes {@code notification_outbox}. Every method is one autocommit statement, run from
 * a background thread. Result updates only touch rows still pending ({@code state = 1}), so a late
 * result can never undo a finished row.
 */
@ApplicationScoped
public class OutboxStore {
  /** A pending row the recovery sweep has leased. */
  public record Leased(UUID notificationId, int attempts) {}

  /** What the sender needs to address and vet a notification. */
  public record Target(UUID recipientId, boolean eligible) {}

  @Inject AgroalDataSource database;

  /** Leases up to {@code limit} due rows; {@code SKIP LOCKED} keeps instances from colliding. */
  public List<Leased> claimDue(int limit, Duration lease) throws SQLException {
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement(
                """
                WITH due AS (
                  SELECT notification_id FROM notification_outbox
                   WHERE state = 1 AND next_attempt_at <= now()
                     AND (lease_expires_at IS NULL OR lease_expires_at <= now())
                   ORDER BY next_attempt_at, notification_id
                   LIMIT ? FOR UPDATE SKIP LOCKED)
                UPDATE notification_outbox o
                   SET lease_token = gen_random_uuid(),
                       lease_expires_at = now() + make_interval(secs => ?)
                  FROM due WHERE o.notification_id = due.notification_id
                RETURNING o.notification_id, o.attempts
                """)) {
      query.setInt(1, limit);
      query.setDouble(2, lease.toMillis() / 1000.0);
      var claimed = new ArrayList<Leased>();
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          claimed.add(new Leased(rows.getObject(1, UUID.class), rows.getInt(2)));
        }
      }
      return claimed;
    }
  }

  /**
   * Re-checks, just before sending, that the comment (an article like has none) is live and its
   * article is published by a public author, using the same rule as the API. A notification that no
   * longer exists is simply absent from the result.
   */
  public Map<UUID, Target> targets(Collection<UUID> ids) throws SQLException {
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement(
                "SELECT n.id, n.recipient_id, (c.removed_at IS NULL AND "
                    + EngagementVisibility.ENGAGEABLE_JOINED
                    + ") FROM notifications n LEFT JOIN comments c ON c.id = n.comment_id"
                    + " JOIN posts p ON p.id = n.post_id"
                    + " JOIN authors a ON a.id = p.author_id"
                    + " LEFT JOIN publications pub ON pub.post_id = p.id"
                    + " WHERE n.id = ANY(?)")) {
      query.setArray(1, uuids(connection, ids));
      var found = new HashMap<UUID, Target>();
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          found.put(
              rows.getObject(1, UUID.class),
              new Target(rows.getObject(2, UUID.class), rows.getBoolean(3)));
        }
      }
      return found;
    }
  }

  public int markPublished(Collection<UUID> ids) throws SQLException {
    return update(
        """
        UPDATE notification_outbox
           SET state = 2, published_at = now(), last_error_code = NULL,
               lease_token = NULL, lease_expires_at = NULL
         WHERE notification_id = ANY(?) AND state = 1
        """,
        ids,
        null);
  }

  /** Ends rows that should not be sent: the target is gone, or the row is too old to matter. */
  public int markSkipped(Collection<UUID> ids, String reason) throws SQLException {
    return update(
        """
        UPDATE notification_outbox
           SET state = 3, last_error_code = ?, lease_token = NULL, lease_expires_at = NULL
         WHERE notification_id = ANY(?) AND state = 1
        """,
        ids,
        reason);
  }

  /**
   * Counts a failed attempt. Unless {@code last}, the row is retried after {@code delay}; when
   * {@code last} it ends as failed.
   */
  public int retry(Collection<UUID> ids, String code, Duration delay, boolean last)
      throws SQLException {
    try (var connection = database.getConnection();
        var update =
            connection.prepareStatement(
                """
                UPDATE notification_outbox
                   SET attempts = attempts + 1,
                       state = CASE WHEN ? THEN 4 ELSE 1 END,
                       next_attempt_at = now() + make_interval(secs => ?),
                       last_error_code = ?, lease_token = NULL, lease_expires_at = NULL
                 WHERE notification_id = ANY(?) AND state = 1
                """)) {
      update.setBoolean(1, last);
      update.setDouble(2, delay.toMillis() / 1000.0);
      update.setString(3, code);
      update.setArray(4, uuids(connection, ids));
      return update.executeUpdate();
    }
  }

  /** Hands rows back untried, without counting an attempt. */
  public int release(Collection<UUID> ids, Duration after) throws SQLException {
    try (var connection = database.getConnection();
        var update =
            connection.prepareStatement(
                """
                UPDATE notification_outbox
                   SET next_attempt_at = now() + make_interval(secs => ?),
                       lease_token = NULL, lease_expires_at = NULL
                 WHERE notification_id = ANY(?) AND state = 1
                """)) {
      update.setDouble(1, after.toMillis() / 1000.0);
      update.setArray(2, uuids(connection, ids));
      return update.executeUpdate();
    }
  }

  /** Gives up on pending rows created more than {@code age} ago. */
  public int expirePendingOlderThan(Duration age) throws SQLException {
    try (var connection = database.getConnection();
        var update =
            connection.prepareStatement(
                """
                UPDATE notification_outbox
                   SET state = 3, last_error_code = 'expired',
                       lease_token = NULL, lease_expires_at = NULL
                 WHERE state = 1 AND created_at < now() - make_interval(secs => ?)
                """)) {
      update.setDouble(1, age.toMillis() / 1000.0);
      return update.executeUpdate();
    }
  }

  /** Deletes finished rows: published or skipped after 7 days, failed after 30. */
  public int deleteFinished() throws SQLException {
    try (var connection = database.getConnection();
        var delete =
            connection.prepareStatement(
                """
                DELETE FROM notification_outbox
                 WHERE (state IN (2, 3) AND created_at < now() - interval '7 days')
                    OR (state = 4 AND created_at < now() - interval '30 days')
                """)) {
      return delete.executeUpdate();
    }
  }

  private int update(String sql, Collection<UUID> ids, String text) throws SQLException {
    try (var connection = database.getConnection();
        PreparedStatement update = connection.prepareStatement(sql)) {
      int next = 1;
      if (text != null) {
        update.setString(next++, text);
      }
      update.setArray(next, uuids(connection, ids));
      return update.executeUpdate();
    }
  }

  private static java.sql.Array uuids(Connection connection, Collection<UUID> ids)
      throws SQLException {
    return connection.createArrayOf("uuid", ids.toArray());
  }
}
