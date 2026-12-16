package com.zukx.features.reader;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.features.publishing.PublicationService;
import com.zukx.features.publishing.PublicationService.Tag;
import com.zukx.features.publishing.ReadTime;
import com.zukx.shared.http.CursorCodec;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.WebApplicationException;
import java.io.IOException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@ApplicationScoped
public class ReaderQueries {
  private static final int PAGE_SIZE = 20;
  private static final String AUTHOR =
      """
      SELECT a.id, a.handle, a.visibility_code, a.bio, a.profile_image_asset_id, a.wall_cover_asset_id,
          concat_ws(' ', a.first_name, a.last_name) AS name
      FROM authors a WHERE a.handle IS NOT NULL AND
      """;
  private static final String LIVE =
      """
      FROM posts p JOIN publications l ON p.id = l.post_id AND p.author_id = l.author_id
      WHERE p.author_id = ? AND p.lifecycle_state_code = 1
        AND p.slug IS NOT NULL AND p.first_published_at IS NOT NULL
      """;
  private static final String CARDS =
      """
      SELECT p.id, p.slug, p.first_published_at, p.featured_position, l.title, l.description,
          l.summary, l.cover_asset_id,
          (SELECT label FROM publication_tags WHERE post_id = p.id AND position = 1) AS first_tag
      """
          + LIVE;

  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @Inject PublicationService publications;
  @Inject CursorCodec cursors;

  @Transactional(rollbackOn = Exception.class)
  public Result wall(String handle, String filter, String cursor) throws SQLException {
    try (var connection = database.getConnection()) {
      readSnapshot(connection);
      var author = author(connection, "a.handle = ?", handle);
      if (author == null) {
        return new Missing();
      }
      if (author.privateAccount()) {
        return new Notice("private", handle);
      }
      return wall(connection, author, filter, cursor, false);
    }
  }

  @Transactional(rollbackOn = Exception.class)
  public Wall wallPreview(UUID id, String tag, String cursor) throws SQLException {
    try (var connection = database.getConnection()) {
      readSnapshot(connection);
      var author = author(connection, "a.id = ?", id);
      if (author == null) {
        throw new WebApplicationException(404);
      }
      return wall(connection, author, tag, cursor, true);
    }
  }

  @Transactional(rollbackOn = Exception.class)
  public Result article(String handle, String slug) throws SQLException, IOException {
    try (var connection = database.getConnection()) {
      readSnapshot(connection);
      var author = author(connection, "a.handle = ?", handle);
      if (author == null) {
        return new Missing();
      }
      if (author.privateAccount()) {
        return new Notice("private", handle);
      }
      try (var query =
          connection.prepareStatement(
              "SELECT p.id, p.slug, p.first_published_at, l.*, "
                  + "coalesce((SELECT s.unique_views FROM post_stats s WHERE s.post_id = p.id), 0) "
                  + "AS unique_views "
                  + LIVE
                  + """
            AND p.id = (SELECT post_id FROM post_slug_claims WHERE author_id = ? AND slug = ?)
          """)) {
        query.setObject(1, author.id());
        query.setObject(2, author.id());
        query.setString(3, slug);
        try (var row = query.executeQuery()) {
          if (!row.next()) {
            return new Missing();
          }
          if (!slug.equals(row.getString("slug"))) {
            return new Notice("moved", handle);
          }
          String canonical = row.getString("canonical_url_override");
          var blocks = json.readTree(row.getString("blocks"));
          Integer stored = row.getObject("read_seconds", Integer.class);
          int readSeconds = stored == null ? ReadTime.seconds(blocks) : stored;
          return new Article(
              "public",
              row.getObject("id", UUID.class),
              handle,
              author.profile().name(),
              slug,
              row.getString("title"),
              row.getString("description"),
              row.getObject("first_published_at", OffsetDateTime.class),
              row.getObject("cover_asset_id", UUID.class),
              canonical == null ? publications.articleUrl(handle, slug) : canonical,
              row.getInt("reader_theme_code"),
              row.getBoolean("wide"),
              publications.tags(connection, row.getObject("id", UUID.class)),
              blocks,
              row.getLong("unique_views"),
              readSeconds,
              ReadTime.threshold(readSeconds));
        }
      }
    }
  }

  private Wall wall(
      Connection connection, Author author, String filter, String cursor, boolean owner)
      throws SQLException {
    String tag = filter == null ? "" : filter;
    if (tag.length() > 140 || !tag.matches("[a-z0-9-]*")) {
      throw new WebApplicationException(422);
    }
    var after = cursors.decode(cursor, author.id(), tag);
    var featured = new ArrayList<Card>();
    try (var query =
        connection.prepareStatement(
            CARDS + " AND p.featured_position IS NOT NULL ORDER BY p.featured_position")) {
      query.setObject(1, author.id());
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          featured.add(card(rows, owner));
        }
      }
    }
    String filtered =
        tag.isEmpty()
            ? ""
            : """
        AND EXISTS (SELECT 1 FROM publication_tags pt JOIN tags t ON pt.tag_id = t.id
                    WHERE pt.post_id = p.id AND t.slug = ?)
        """;
    String boundary = after == null ? "" : " AND (p.first_published_at, p.id) < (?, ?)";
    var entries = new ArrayList<Card>();
    var positions = new ArrayList<CursorCodec.Position>();
    try (var query =
        connection.prepareStatement(
            CARDS
                + filtered
                + boundary
                + " ORDER BY p.first_published_at DESC, p.id DESC LIMIT ?")) {
      query.setObject(1, author.id());
      int index = 2;
      if (!tag.isEmpty()) {
        query.setString(index++, tag);
      }
      if (after != null) {
        query.setObject(index++, after.date());
        query.setObject(index++, after.id());
      }
      query.setInt(index, PAGE_SIZE + 1);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          var value = card(rows, owner);
          entries.add(value);
          positions.add(
              new CursorCodec.Position(value.firstPublishedAt(), rows.getObject("id", UUID.class)));
        }
      }
    }
    String next = null;
    if (entries.size() > PAGE_SIZE) {
      entries.removeLast();
      next = cursors.encode(author.id(), tag, positions.get(PAGE_SIZE - 1));
    }
    return new Wall(
        "public",
        author.profile(),
        count(connection, author.id()),
        featured,
        entries,
        availableTags(connection, author.id()),
        next);
  }

  private static void readSnapshot(Connection connection) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");
    }
  }

  private static Author author(Connection connection, String key, Object value)
      throws SQLException {
    try (var query = connection.prepareStatement(AUTHOR + " " + key)) {
      query.setObject(1, value);
      try (var row = query.executeQuery()) {
        if (!row.next()) {
          return null;
        }
        String handle = row.getString("handle");
        String name = row.getString("name").strip();
        var profile =
            new Profile(
                handle,
                name.isEmpty() ? "@" + handle : name,
                row.getString("bio"),
                row.getObject("profile_image_asset_id", UUID.class),
                row.getObject("wall_cover_asset_id", UUID.class));
        return new Author(
            row.getObject("id", UUID.class), row.getInt("visibility_code") != 1, profile);
      }
    }
  }

  private static Card card(ResultSet row, boolean owner) throws SQLException {
    return new Card(
        row.getString("slug"),
        row.getString("title"),
        row.getString("description"),
        row.getString("summary"),
        row.getObject("first_published_at", OffsetDateTime.class),
        row.getObject("cover_asset_id", UUID.class),
        row.getObject("featured_position", Integer.class),
        row.getString("first_tag"),
        owner ? row.getObject("id", UUID.class) : null);
  }

  private static long count(Connection connection, UUID author) throws SQLException {
    try (var query = connection.prepareStatement("SELECT count(*) " + LIVE)) {
      query.setObject(1, author);
      try (var rows = query.executeQuery()) {
        rows.next();
        return rows.getLong(1);
      }
    }
  }

  private static List<Tag> availableTags(Connection connection, UUID author) throws SQLException {
    try (var query =
        connection.prepareStatement(
            """
        SELECT slug, label FROM (
          SELECT DISTINCT ON (t.slug) t.slug, pt.label
          FROM tags t JOIN publication_tags pt ON t.id = pt.tag_id
          JOIN posts p ON p.id = pt.post_id JOIN publications l ON p.id = l.post_id
          WHERE p.author_id = ? AND p.lifecycle_state_code = 1 AND p.slug IS NOT NULL
            AND p.first_published_at IS NOT NULL
          ORDER BY t.slug, p.first_published_at DESC, p.id DESC
        ) tags ORDER BY lower(label), slug
        """)) {
      query.setObject(1, author);
      var results = new ArrayList<Tag>();
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          results.add(new Tag(rows.getString("slug"), rows.getString("label")));
        }
      }
      return results;
    }
  }

  @Transactional(rollbackOn = Exception.class)
  public SitemapPayload sitemap() throws SQLException {
    try (var connection = database.getConnection()) {
      readSnapshot(connection);
      var authors = new ArrayList<SitemapAuthor>();
      try (var query =
          connection.prepareStatement(
              """
              SELECT handle
              FROM authors
              WHERE visibility_code = 1
                AND sample_completed = true
                AND handle IS NOT NULL
              ORDER BY handle
              LIMIT 45000
              """)) {
        try (var rows = query.executeQuery()) {
          while (rows.next()) {
            authors.add(new SitemapAuthor(rows.getString("handle")));
          }
        }
      }

      var posts = new ArrayList<SitemapPost>();
      try (var query =
          connection.prepareStatement(
              """
              SELECT a.handle, p.slug, p.first_published_at, l.published_at
              FROM posts p
              JOIN authors a ON a.id = p.author_id
              JOIN publications l ON p.id = l.post_id AND p.author_id = l.author_id
              WHERE a.visibility_code = 1
                AND a.sample_completed = true
                AND a.handle IS NOT NULL
                AND p.lifecycle_state_code = 1
                AND p.slug IS NOT NULL
                AND p.first_published_at IS NOT NULL
                AND l.canonical_url_override IS NULL
              ORDER BY p.first_published_at DESC
              LIMIT 45000
              """)) {
        try (var rows = query.executeQuery()) {
          while (rows.next()) {
            var publishedAt = rows.getObject("first_published_at", OffsetDateTime.class);
            var republishedAt = rows.getObject("published_at", OffsetDateTime.class);
            posts.add(
                new SitemapPost(
                    rows.getString("handle"),
                    rows.getString("slug"),
                    republishedAt != null ? republishedAt : publishedAt));
          }
        }
      }
      return new SitemapPayload(authors, posts);
    }
  }

  public sealed interface Result permits Wall, Article, Missing, Notice {}

  public record Missing(String state) implements Result {
    public Missing() {
      this("missing");
    }
  }

  public record Notice(String state, String handle) implements Result {}

  private record Author(UUID id, boolean privateAccount, Profile profile) {}

  public record Profile(
      String handle, String name, String bio, UUID profileImageAssetId, UUID wallCoverAssetId) {}

  public record Card(
      String slug,
      String title,
      String description,
      String summary,
      OffsetDateTime firstPublishedAt,
      UUID coverAssetId,
      Integer position,
      String firstTag,
      @JsonInclude(JsonInclude.Include.NON_NULL) UUID ownerPostId) {}

  public record Wall(
      String state,
      Profile profile,
      long total,
      List<Card> featured,
      List<Card> posts,
      List<Tag> tags,
      String cursor)
      implements Result {}

  public record Article(
      String state,
      UUID postId,
      String handle,
      String authorName,
      String slug,
      String title,
      String description,
      OffsetDateTime firstPublishedAt,
      UUID coverAssetId,
      String canonicalUrl,
      int readerThemeCode,
      boolean wide,
      List<Tag> tags,
      JsonNode blocks,
      long uniqueViews,
      int readSeconds,
      int readThresholdSeconds)
      implements Result {}

  public record SitemapAuthor(String handle) {}

  public record SitemapPost(String handle, String slug, OffsetDateTime lastModified) {}

  public record SitemapPayload(List<SitemapAuthor> authors, List<SitemapPost> posts) {}
}
