package com.zukx.features.publishing;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.WebApplicationException;
import java.sql.Connection;
import java.sql.SQLException;
import java.text.Normalizer;
import java.util.Locale;
import java.util.UUID;

@ApplicationScoped
public class SlugClaimService {
  public static String slugify(String value) {
    return Normalizer.normalize(value, Normalizer.Form.NFKD)
        .replaceAll("\\p{M}", "")
        .toLowerCase(Locale.ROOT)
        .replaceAll("[^a-z0-9]+", "-")
        .replaceAll("^-|-$", "");
  }

  public void claim(Connection connection, UUID author, UUID post, String slug)
      throws SQLException {
    if (slug == null || slug.length() > 120 || !slug.matches("[a-z0-9]+(-[a-z0-9]+)*")) {
      throw new WebApplicationException(422);
    }
    try (var insert =
        connection.prepareStatement(
            """
        INSERT INTO post_slug_claims (author_id, slug, post_id) VALUES (?, ?, ?)
        ON CONFLICT (author_id, slug) DO NOTHING
        """)) {
      insert.setObject(1, author);
      insert.setString(2, slug);
      insert.setObject(3, post);
      if (insert.executeUpdate() == 1) {
        return;
      }
    }
    try (var query =
        connection.prepareStatement(
            "SELECT post_id FROM post_slug_claims WHERE author_id = ? AND slug = ?")) {
      query.setObject(1, author);
      query.setString(2, slug);
      try (var result = query.executeQuery()) {
        if (!result.next() || !post.equals(result.getObject(1, UUID.class))) {
          throw new WebApplicationException(409);
        }
      }
    }
  }

  public String suggest(Connection connection, UUID author, UUID post, String title)
      throws SQLException {
    String base = slugify(title);
    if (base.isEmpty()) {
      base = "untitled-post";
    }
    if (base.length() > 100) {
      base = base.substring(0, 100).replaceAll("-$", "");
    }
    try (var query =
        connection.prepareStatement(
            "SELECT 1 FROM post_slug_claims WHERE author_id = ? AND slug = ? AND post_id <> ?")) {
      query.setObject(1, author);
      query.setObject(3, post);
      for (int index = 1; ; index++) {
        String candidate = index == 1 ? base : base + "-" + index;
        query.setString(2, candidate);
        try (var result = query.executeQuery()) {
          if (!result.next()) {
            return candidate;
          }
        }
      }
    }
  }
}
