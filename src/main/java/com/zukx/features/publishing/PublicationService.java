package com.zukx.features.publishing;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.features.drafts.DraftService;
import com.zukx.features.posts.PostService;
import com.zukx.features.posts.PostService.Draft;
import com.zukx.features.readership.ReadershipCaches;
import com.zukx.shared.http.ApiErrorMapper;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.WebApplicationException;
import java.io.IOException;
import java.net.URI;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@ApplicationScoped
public class PublicationService {
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @Inject PostService posts;
  @Inject SlugClaimService slugs;
  @Inject ReadershipCaches readership;

  @ConfigProperty(name = "zukx.public.origin")
  String publicOrigin;

  public String articleUrl(String handle, String slug) {
    return URI.create(publicOrigin).resolve("/@" + handle + "/" + slug).toString();
  }

  public Snapshot get(UUID author, UUID post) throws SQLException, IOException {
    try (var connection = database.getConnection()) {
      return read(connection, author, post);
    }
  }

  @Transactional(rollbackOn = Exception.class)
  public PostDetail postDetail(UUID author, UUID post) throws SQLException, IOException {
    try (var connection = database.getConnection();
        var transaction = connection.createStatement()) {
      // Read the draft, live snapshot, and ordered tags at the same database revision.
      transaction.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY");
      var draft = posts.read(connection, author, post);
      if (!"published".equals(draft.status())) {
        return new PostDetail(draft, null, false);
      }
      var live = read(connection, author, draft);
      var metadata =
          new LiveMetadata(
              live.slug(),
              live.firstPublishedAt(),
              live.title(),
              live.description(),
              live.summary(),
              live.coverAssetId(),
              live.canonicalUrl(),
              live.readerThemeCode(),
              live.wide(),
              live.tags(),
              live.publicUrl(),
              live.privateAccount());
      return new PostDetail(draft, metadata, live.pendingReaderChanges());
    }
  }

  public String suggest(UUID author, UUID post, String title) throws SQLException, IOException {
    try (var connection = database.getConnection()) {
      var draft = posts.read(connection, author, post);
      return draft.slug() == null ? slugs.suggest(connection, author, post, title) : draft.slug();
    }
  }

  @Transactional(rollbackOn = Exception.class)
  public Snapshot publish(UUID author, UUID post, long revision, String requestedSlug)
      throws SQLException, IOException {
    try (var connection = database.getConnection()) {
      DraftService.lockWritable(connection, author, post, revision);
      var draft = posts.read(connection, author, post);
      var projection = ReaderProjection.from(draft);
      validate(projection);
      String slug = draft.slug();
      if (slug == null) {
        slug =
            requestedSlug == null
                ? slugs.suggest(connection, author, post, draft.title())
                : requestedSlug;
        slugs.claim(connection, author, post, slug);
      }
      updatePost(connection, post, slug);
      saveSnapshot(connection, author, post, revision, projection);
      saveTags(connection, post, projection.tagLabels());
      saveAssets(connection, author, post, projection.blocks());
      readership.invalidateGateAfterCommit(post);
      return read(connection, author, post);
    }
  }

  @Transactional(rollbackOn = Exception.class)
  public Snapshot move(UUID author, UUID post, long revision, String slug)
      throws SQLException, IOException {
    try (var connection = database.getConnection()) {
      DraftService.lockWritable(connection, author, post, revision);
      var snapshot = read(connection, author, post);
      if (!snapshot.slug().equals(slug)) {
        slugs.claim(connection, author, post, slug);
        updatePost(connection, post, slug);
      }
      return read(connection, author, post);
    }
  }

  private static void validate(ReaderProjection projection) {
    var errors = problems(projection);
    if (!errors.isEmpty()) {
      throw new ApiErrorMapper.ValidationException(errors);
    }
  }

  /** What stops this version from being published, by field; empty when nothing does. */
  public static Map<String, String> problems(ReaderProjection projection) {
    var errors = new LinkedHashMap<String, String>();
    if (projection.title().isBlank()) {
      errors.put("title", "Add a title before publishing.");
    }
    if (projection.description().isBlank()) {
      errors.put("description", "Add a description before publishing.");
    }
    if (projection.blocks().isEmpty()) {
      errors.put("blocks", "Add reader content before publishing.");
    }
    return errors;
  }

  private static void updatePost(Connection connection, UUID post, String slug)
      throws SQLException {
    try (var update =
        connection.prepareStatement(
            """
        UPDATE posts SET slug = ?, first_published_at = coalesce(first_published_at, now()),
            updated_at = now(), revision = revision + 1 WHERE id = ?
        """)) {
      update.setString(1, slug);
      update.setObject(2, post);
      update.executeUpdate();
    }
  }

  private void saveSnapshot(
      Connection connection, UUID author, UUID post, long revision, ReaderProjection projection)
      throws SQLException, IOException {
    try (var write =
        connection.prepareStatement(
            """
        INSERT INTO publications (post_id, author_id, source_revision, title, description, blocks,
            summary, cover_asset_id, canonical_url_override, reader_theme_code, wide, content_format_version, read_seconds)
        VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT (post_id) DO UPDATE SET source_revision = excluded.source_revision,
            title = excluded.title, description = excluded.description, blocks = excluded.blocks,
            summary = excluded.summary, cover_asset_id = excluded.cover_asset_id,
            canonical_url_override = excluded.canonical_url_override, reader_theme_code = excluded.reader_theme_code,
            wide = excluded.wide, content_format_version = excluded.content_format_version,
            read_seconds = excluded.read_seconds, published_at = now()
        """)) {
      write.setObject(1, post);
      write.setObject(2, author);
      write.setLong(3, revision);
      write.setString(4, projection.title());
      write.setString(5, projection.description());
      write.setString(6, json.writeValueAsString(projection.blocks()));
      write.setString(7, projection.summary());
      write.setObject(8, projection.coverAssetId());
      write.setString(9, projection.canonicalUrlOverride());
      write.setInt(10, projection.readerThemeCode());
      write.setBoolean(11, projection.wide());
      write.setInt(12, projection.contentFormatVersion());
      write.setInt(13, ReadTime.seconds(projection.blocks()));
      write.executeUpdate();
    }
  }

  private static void saveAssets(Connection connection, UUID author, UUID post, JsonNode blocks)
      throws SQLException {
    clearLinks(connection, post, "DELETE FROM publication_assets WHERE post_id = ?");
    try (var insert =
        connection.prepareStatement(
            """
        INSERT INTO publication_assets (post_id, author_id, asset_id) VALUES (?, ?, ?)
        ON CONFLICT DO NOTHING
        """)) {
      for (var block : blocks) {
        if ("image".equals(block.path("type").asText())) {
          insert.setObject(1, post);
          insert.setObject(2, author);
          insert.setObject(3, UUID.fromString(block.path("assetId").asText()));
          insert.addBatch();
        }
      }
      insert.executeBatch();
    }
  }

  private static void saveTags(Connection connection, UUID post, List<String> labels)
      throws SQLException {
    clearLinks(connection, post, "DELETE FROM publication_tags WHERE post_id = ?");
    try (var link =
        connection.prepareStatement(
            "INSERT INTO publication_tags (post_id, tag_id, label, position) VALUES (?, ?, ?, ?)")) {
      // Insert in normalized name order so concurrent publications acquire tag locks consistently.
      var ordered =
          labels.stream()
              .sorted(java.util.Comparator.comparing(label -> label.toLowerCase(Locale.ROOT)))
              .toList();
      for (String label : ordered) {
        int position = labels.indexOf(label) + 1;
        link.setObject(1, post);
        link.setObject(2, tagId(connection, label));
        link.setString(3, label);
        link.setInt(4, position);
        link.addBatch();
      }
      link.executeBatch();
    }
  }

  private static void clearLinks(Connection connection, UUID post, String sql) throws SQLException {
    try (var remove = connection.prepareStatement(sql)) {
      remove.setObject(1, post);
      remove.executeUpdate();
    }
  }

  private static UUID tagId(Connection connection, String label) throws SQLException {
    String normalized = label.toLowerCase(Locale.ROOT);
    String slug = SlugClaimService.slugify(label);
    if (slug.isBlank()) {
      slug = "tag";
    }
    UUID id = UUID.randomUUID();
    try (var insert =
            connection.prepareStatement(
                "INSERT INTO tags (id, normalized_name, slug) VALUES (?, ?, ?) ON CONFLICT DO NOTHING");
        var query = connection.prepareStatement("SELECT id FROM tags WHERE normalized_name = ?")) {
      insert.setObject(1, id);
      insert.setString(2, normalized);
      query.setString(1, normalized);
      for (String candidate : List.of(slug, slug + "-" + id)) {
        insert.setString(3, candidate);
        if (insert.executeUpdate() == 1) {
          return id;
        }
        try (var row = query.executeQuery()) {
          if (row.next()) {
            return row.getObject(1, UUID.class);
          }
        }
      }
    }
    throw new SQLException("Unable to assign tag address");
  }

  private Snapshot read(Connection connection, UUID author, UUID post)
      throws SQLException, IOException {
    return read(connection, author, posts.read(connection, author, post));
  }

  private Snapshot read(Connection connection, UUID author, Draft draft)
      throws SQLException, IOException {
    UUID post = draft.id();
    try (var query =
        connection.prepareStatement(
            """
        SELECT l.*, p.slug, p.first_published_at, p.revision, a.handle, a.visibility_code
        FROM publications l JOIN posts p ON l.post_id = p.id JOIN authors a ON a.id = p.author_id
        WHERE l.author_id = ? AND l.post_id = ?
        """)) {
      query.setObject(1, author);
      query.setObject(2, post);
      try (var row = query.executeQuery()) {
        if (!row.next()) {
          throw new WebApplicationException(404);
        }
        var tags = tags(connection, post);
        var projection =
            new ReaderProjection(
                row.getString("title"),
                row.getString("description"),
                json.readTree(row.getString("blocks")),
                row.getObject("cover_asset_id", UUID.class),
                row.getString("canonical_url_override"),
                row.getInt("reader_theme_code"),
                row.getBoolean("wide"),
                row.getInt("content_format_version"),
                tags.stream().map(Tag::label).toList());
        String slug = row.getString("slug");
        String url = articleUrl(row.getString("handle"), slug);
        boolean visible = row.getInt("visibility_code") == 1;
        return new Snapshot(
            row.getLong("revision"),
            slug,
            row.getObject("first_published_at", OffsetDateTime.class),
            projection.title(),
            projection.description(),
            row.getString("summary"),
            projection.blocks(),
            projection.coverAssetId(),
            projection.canonicalUrlOverride(),
            projection.canonicalUrlOverride() == null ? url : projection.canonicalUrlOverride(),
            projection.readerThemeCode(),
            projection.wide(),
            projection.contentFormatVersion(),
            tags,
            visible ? url : null,
            !visible,
            !projection.equals(ReaderProjection.from(draft)));
      }
    }
  }

  public List<Tag> tags(Connection connection, UUID post) throws SQLException {
    try (var query =
        connection.prepareStatement(
            """
        SELECT t.slug, pt.label FROM publication_tags pt JOIN tags t ON t.id = pt.tag_id
        WHERE pt.post_id = ? ORDER BY pt.position
        """)) {
      query.setObject(1, post);
      var tags = new ArrayList<Tag>();
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          tags.add(new Tag(rows.getString("slug"), rows.getString("label")));
        }
      }
      return tags;
    }
  }

  public record PostDetail(
      @JsonUnwrapped Draft draft, LiveMetadata publication, boolean pendingReaderChanges) {}

  public record LiveMetadata(
      String slug,
      OffsetDateTime firstPublishedAt,
      String title,
      String description,
      String summary,
      UUID coverAssetId,
      String canonicalUrl,
      int readerThemeCode,
      boolean wide,
      List<Tag> tags,
      String publicUrl,
      boolean privateAccount) {}

  public record Tag(String slug, String label) {}

  public record Snapshot(
      long revision,
      String slug,
      OffsetDateTime firstPublishedAt,
      String title,
      String description,
      String summary,
      JsonNode blocks,
      UUID coverAssetId,
      String canonicalUrlOverride,
      String canonicalUrl,
      int readerThemeCode,
      boolean wide,
      int contentFormatVersion,
      List<Tag> tags,
      String publicUrl,
      boolean privateAccount,
      boolean pendingReaderChanges) {}
}
