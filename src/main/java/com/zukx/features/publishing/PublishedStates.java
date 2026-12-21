package com.zukx.features.publishing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.features.posts.PostService.Draft;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * For a list of posts: where readers find each published one and whether its draft has moved on.
 * One query for all of them, with the same comparison {@link PublicationService} makes for one.
 */
@ApplicationScoped
public class PublishedStates {
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @Inject PublicationService publications;

  /** {@code publicUrl} is null for a private account. */
  public record State(String slug, String publicUrl, boolean pendingReaderChanges) {}

  /** Posts that are not the author's, or not published, are left out. */
  @Transactional(rollbackOn = Exception.class)
  public Map<UUID, State> of(UUID author, List<UUID> posts) throws SQLException, IOException {
    var states = new HashMap<UUID, State>();
    if (posts.isEmpty()) {
      return states;
    }
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement(
                """
        SELECT p.id, p.slug, a.handle, a.visibility_code,
            d.title, d.description, d.blocks, d.thumbnail_asset_id, d.tag_labels,
            d.canonical_url_override, d.reader_theme_code, d.wide, d.content_format_version,
            l.title AS live_title, l.description AS live_description, l.blocks AS live_blocks,
            l.cover_asset_id, l.canonical_url_override AS live_canonical_url,
            l.reader_theme_code AS live_theme, l.wide AS live_wide,
            l.content_format_version AS live_format,
            ARRAY(SELECT label FROM publication_tags WHERE post_id = p.id ORDER BY position)
                AS live_tags
        FROM posts p
        JOIN working_drafts d ON d.post_id = p.id
        JOIN publications l ON l.post_id = p.id
        JOIN authors a ON a.id = p.author_id
        WHERE p.author_id = ? AND p.id = ANY(?) AND p.lifecycle_state_code = 1
        """)) {
      var ids = connection.createArrayOf("uuid", posts.toArray());
      query.setObject(1, author);
      query.setArray(2, ids);
      // Drafts can be large: hold a few rows at a time, not every post's content at once.
      query.setFetchSize(5);
      try (var row = query.executeQuery()) {
        while (row.next()) {
          String slug = row.getString("slug");
          boolean visible = row.getInt("visibility_code") == 1;
          states.put(
              row.getObject("id", UUID.class),
              new State(
                  slug,
                  visible ? publications.articleUrl(row.getString("handle"), slug) : null,
                  !live(row).equals(ReaderProjection.from(draft(row)))));
        }
      } finally {
        ids.free();
      }
    }
    return states;
  }

  private ReaderProjection live(ResultSet row) throws SQLException, IOException {
    return new ReaderProjection(
        row.getString("live_title"),
        row.getString("live_description"),
        blocks(row, "live_blocks"),
        row.getObject("cover_asset_id", UUID.class),
        row.getString("live_canonical_url"),
        row.getInt("live_theme"),
        row.getBoolean("live_wide"),
        row.getInt("live_format"),
        labels(row, "live_tags"));
  }

  /** Only what {@link ReaderProjection#from} reads; the rest is left empty. */
  private Draft draft(ResultSet row) throws SQLException, IOException {
    return new Draft(
        null,
        0,
        null,
        null,
        null,
        null,
        row.getString("title"),
        blocks(row, "blocks"),
        row.getString("description"),
        row.getObject("thumbnail_asset_id", UUID.class),
        labels(row, "tag_labels"),
        row.getString("canonical_url_override"),
        row.getInt("reader_theme_code"),
        row.getBoolean("wide"),
        row.getInt("content_format_version"));
  }

  private JsonNode blocks(ResultSet row, String column) throws SQLException, IOException {
    return json.readTree(row.getString(column));
  }

  private static List<String> labels(ResultSet row, String column) throws SQLException {
    var array = row.getArray(column);
    try {
      return List.of((String[]) array.getArray());
    } finally {
      array.free();
    }
  }
}
