package com.zukx.features.engagement.service;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.WebApplicationException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

/**
 * The single "engageable" rule: a post accepts and shows engagement only while it is live in the
 * public reader. This mirrors the reader's live predicate (published lifecycle state, a
 * publication, a first-publication time) and additionally requires a public author.
 */
@ApplicationScoped
public class EngagementVisibility {
  /**
   * SQL predicate over {@code posts p} joined to {@code authors a} on {@code a.id = p.author_id}.
   */
  public static final String ENGAGEABLE =
      """
      p.lifecycle_state_code = 1 AND p.slug IS NOT NULL AND p.first_published_at IS NOT NULL
        AND a.visibility_code = 1
        AND EXISTS (SELECT 1 FROM publications l WHERE l.post_id = p.id AND l.author_id = p.author_id)
      """;

  /**
   * The same rule for list queries that already {@code LEFT JOIN publications pub}. Reusing that
   * join keeps the check a per-row key lookup; the {@code EXISTS} form above can plan as a hashed
   * scan of every publication on the platform, which grows with the whole site, not the page.
   */
  public static final String ENGAGEABLE_JOINED =
      """
      p.lifecycle_state_code = 1 AND p.slug IS NOT NULL AND p.first_published_at IS NOT NULL
        AND a.visibility_code = 1 AND pub.post_id IS NOT NULL AND pub.author_id = p.author_id
      """;

  private static final String CHECK =
      "SELECT 1 FROM posts p JOIN authors a ON a.id = p.author_id WHERE p.id = ? AND " + ENGAGEABLE;

  /** Read-time check for public and viewer-specific surfaces. */
  public boolean isEngageable(Connection connection, UUID post) throws SQLException {
    return exists(connection, CHECK, post);
  }

  /**
   * Write-time check. It takes shared row locks on the post and its author, in the same order the
   * lifecycle paths lock them (post first), so an archive, unpublish, delete, or privacy change
   * either completes before this write or waits for it. Throws {@code 404} when unavailable.
   */
  public void requireForWrite(Connection connection, UUID post) throws SQLException {
    if (!exists(connection, CHECK + " FOR SHARE OF p, a", post)) {
      throw new WebApplicationException(404);
    }
  }

  private static boolean exists(Connection connection, String sql, UUID post) throws SQLException {
    try (var query = connection.prepareStatement(sql)) {
      query.setObject(1, post);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }
}
