package com.zukx.features.posts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.WebApplicationException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

@ApplicationScoped
public class PostService {
  private static final int PAGE_SIZE = 50;
  private static final String COLUMNS =
      "p.id, p.revision, p.lifecycle_state_code, p.featured_position, p.updated_at, d.title,"
          + " l.post_id IS NOT NULL AS published";
  private static final String FROM =
      """
       FROM posts p JOIN working_drafts d ON d.post_id = p.id
       LEFT JOIN publications l ON l.post_id = p.id
       WHERE p.author_id = ? AND p.lifecycle_state_code IN (1, 2)
      """;
  private static final String DETAIL =
      "SELECT "
          + COLUMNS
          + ", p.slug, p.first_published_at, d.blocks, d.description, d.thumbnail_asset_id,"
          + " d.tag_labels, d.canonical_url_override, d.reader_theme_code, d.wide, d.content_format_version"
          + FROM;

  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;

  @Transactional(rollbackOn = Exception.class)
  public Draft create(UUID author, UUID id, UUID copyFrom, long sourceRevision)
      throws SQLException, IOException {
    try (var connection = database.getConnection();
        var insert =
            connection.prepareStatement(
                """
            INSERT INTO posts (id, author_id)
            SELECT ?, id FROM authors WHERE id = ? AND handle IS NOT NULL AND sample_completed
            ON CONFLICT DO NOTHING
            """)) {
      insert.setObject(1, id);
      insert.setObject(2, author);
      if (insert.executeUpdate() == 1) {
        if (copyFrom != null) {
          copyDraft(connection, author, copyFrom, sourceRevision, id);
        } else {
          try (var draft =
              connection.prepareStatement(
                  "INSERT INTO working_drafts (post_id, author_id, blocks) VALUES (?, ?, CAST(? AS jsonb))")) {
            draft.setObject(1, id);
            draft.setObject(2, author);
            draft.setString(
                3, "[{\"id\":\"" + UUID.randomUUID() + "\",\"type\":\"text\",\"text\":\"\"}]");
            draft.executeUpdate();
          }
        }
      }
      return read(connection, author, id);
    }
  }

  private static void copyDraft(
      Connection connection, UUID author, UUID source, long revision, UUID destination)
      throws SQLException {
    lockRevision(connection, author, source, revision);
    try (var copy =
            connection.prepareStatement(
                """
                INSERT INTO working_drafts (post_id, author_id, title, description, thumbnail_asset_id,
                    blocks, tag_labels, canonical_url_override, reader_theme_code, wide, content_format_version)
                SELECT ?, author_id, title, description, thumbnail_asset_id, blocks, tag_labels,
                    canonical_url_override, reader_theme_code, wide, content_format_version
                FROM working_drafts WHERE post_id = ? AND author_id = ?
                """);
        var assets =
            connection.prepareStatement(
                """
                INSERT INTO draft_assets (post_id, author_id, asset_id)
                SELECT ?, author_id, asset_id FROM draft_assets WHERE post_id = ? AND author_id = ?
                """)) {
      copy.setObject(1, destination);
      copy.setObject(2, source);
      copy.setObject(3, author);
      copy.executeUpdate();
      assets.setObject(1, destination);
      assets.setObject(2, source);
      assets.setObject(3, author);
      assets.executeUpdate();
    }
  }

  public static int lockRevision(Connection connection, UUID author, UUID post, long revision)
      throws SQLException {
    try (var lock =
        connection.prepareStatement(
            "SELECT revision, lifecycle_state_code FROM posts WHERE id = ? AND author_id = ? FOR UPDATE")) {
      lock.setObject(1, post);
      lock.setObject(2, author);
      try (var row = lock.executeQuery()) {
        if (!row.next() || row.getInt("lifecycle_state_code") == 3) {
          throw new WebApplicationException(404);
        }
        if (row.getLong("revision") != revision) {
          throw new WebApplicationException(412);
        }
        return row.getInt("lifecycle_state_code");
      }
    }
  }

  public Draft get(UUID author, UUID id) throws SQLException, IOException {
    try (var connection = database.getConnection()) {
      return read(connection, author, id);
    }
  }

  public Draft read(Connection connection, UUID author, UUID id) throws SQLException, IOException {
    try (var query = connection.prepareStatement(DETAIL + " AND p.id = ?")) {
      query.setObject(1, author);
      query.setObject(2, id);
      try (var row = query.executeQuery()) {
        if (!row.next()) {
          throw new WebApplicationException(404);
        }
        var tags = row.getArray("tag_labels");
        try {
          return new Draft(
              id,
              row.getLong("revision"),
              status(row),
              row.getString("slug"),
              row.getObject("first_published_at", OffsetDateTime.class),
              row.getObject("featured_position", Integer.class),
              row.getString("title"),
              json.readTree(row.getString("blocks")),
              row.getString("description"),
              row.getObject("thumbnail_asset_id", UUID.class),
              List.of((String[]) tags.getArray()),
              row.getString("canonical_url_override"),
              row.getInt("reader_theme_code"),
              row.getBoolean("wide"),
              row.getInt("content_format_version"));
        } finally {
          tags.free();
        }
      }
    }
  }

  public Page list(UUID author, String cursor) throws SQLException {
    Cursor after = Cursor.parse(cursor);
    String boundary = after == null ? "" : " AND (p.updated_at, p.id) < (?, ?)";
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement(
                "SELECT "
                    + COLUMNS
                    + FROM
                    + boundary
                    + " ORDER BY p.updated_at DESC, p.id DESC LIMIT ?")) {
      query.setObject(1, author);
      if (after != null) {
        query.setObject(2, after.time());
        query.setObject(3, after.id());
      }
      query.setInt(after == null ? 2 : 4, PAGE_SIZE + 1);
      var summaries = new ArrayList<Summary>();
      try (var row = query.executeQuery()) {
        while (row.next()) {
          summaries.add(
              new Summary(
                  row.getObject("id", UUID.class),
                  row.getString("title"),
                  status(row),
                  row.getObject("updated_at", OffsetDateTime.class),
                  row.getObject("featured_position", Integer.class),
                  row.getLong("revision")));
        }
      }
      String next = null;
      if (summaries.size() > PAGE_SIZE) {
        summaries.removeLast();
        Summary last = summaries.getLast();
        next = new Cursor(last.updatedAt(), last.id()).encode();
      }
      return new Page(summaries, next);
    }
  }

  private static String status(ResultSet row) throws SQLException {
    if (row.getInt("lifecycle_state_code") == 2) {
      return "archived";
    }
    return row.getBoolean("published") ? "published" : "draft";
  }

  private record Cursor(OffsetDateTime time, UUID id) {
    private String encode() {
      return Base64.getUrlEncoder()
          .withoutPadding()
          .encodeToString((time + "|" + id).getBytes(StandardCharsets.US_ASCII));
    }

    private static Cursor parse(String value) {
      if (value == null) {
        return null;
      }
      try {
        if (value.length() > 160) {
          throw new IllegalArgumentException();
        }
        String[] parts =
            new String(Base64.getUrlDecoder().decode(value), StandardCharsets.US_ASCII)
                .split("\\|", -1);
        if (parts.length != 2) {
          throw new IllegalArgumentException();
        }
        return new Cursor(OffsetDateTime.parse(parts[0]), UUID.fromString(parts[1]));
      } catch (IllegalArgumentException | java.time.DateTimeException invalid) {
        throw new WebApplicationException(422);
      }
    }
  }

  public record Summary(
      UUID id,
      String title,
      String status,
      OffsetDateTime updatedAt,
      Integer featuredPosition,
      long revision) {}

  public record Page(List<Summary> posts, String cursor) {}

  public record Draft(
      UUID id,
      long revision,
      String status,
      String slug,
      OffsetDateTime firstPublishedAt,
      Integer featuredPosition,
      String title,
      JsonNode blocks,
      String description,
      UUID thumbnailAssetId,
      List<String> tagLabels,
      String canonicalUrlOverride,
      int readerThemeCode,
      boolean wide,
      int contentFormatVersion) {}
}
