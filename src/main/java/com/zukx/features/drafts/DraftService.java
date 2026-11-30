package com.zukx.features.drafts;

import static com.zukx.features.drafts.BlockOperations.fields;
import static com.zukx.features.drafts.BlockOperations.integer;
import static com.zukx.features.drafts.BlockOperations.object;
import static com.zukx.features.drafts.BlockOperations.optionalBoolean;
import static com.zukx.features.drafts.BlockOperations.require;
import static com.zukx.features.drafts.BlockOperations.string;
import static com.zukx.features.drafts.BlockOperations.uri;
import static com.zukx.features.drafts.BlockOperations.uuid;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zukx.features.posts.PostService;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.WebApplicationException;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

@ApplicationScoped
public class DraftService {
  private static final Set<String> SETTINGS =
      Set.of(
          "title",
          "description",
          "thumbnailAssetId",
          "tagLabels",
          "canonicalUrlOverride",
          "readerThemeCode",
          "wide");
  private static final Set<String> REPLACEMENT_FIELDS;
  private static final int MAX_BYTES = 1024 * 1024;

  static {
    var fields = new HashSet<>(SETTINGS);
    fields.add("contentFormatVersion");
    fields.add("blocks");
    REPLACEMENT_FIELDS = Set.copyOf(fields);
  }

  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @Inject PostService posts;

  @Transactional(rollbackOn = Exception.class)
  public PostService.Draft save(
      UUID author, UUID postId, long revision, JsonNode request, boolean replace)
      throws SQLException, IOException {
    var body = object(request);
    require(json.writeValueAsBytes(body).length <= MAX_BYTES);
    int format = integer(body.get("contentFormatVersion"), 1, 1);
    try (var connection = database.getConnection()) {
      lockWritable(connection, author, postId, revision);
      var current = posts.read(connection, author, postId);
      JsonNode blocks;
      ObjectNode metadata;
      if (replace) {
        fields(body, REPLACEMENT_FIELDS);
        blocks = body.get("blocks");
        metadata = body.deepCopy();
        metadata.remove(Set.of("contentFormatVersion", "blocks"));
      } else {
        fields(body, Set.of("contentFormatVersion", "operations", "metadata"));
        metadata = body.has("metadata") ? object(body.get("metadata")) : json.createObjectNode();
        fields(metadata, SETTINGS);
        require(body.has("operations"));
        blocks = BlockOperations.apply(current.blocks(), body.get("operations"));
      }
      byte[] bytes = json.writeValueAsBytes(blocks);
      require(bytes.length <= MAX_BYTES);
      Set<UUID> references = BlockOperations.validate(blocks);
      ObjectNode settings = replace ? json.createObjectNode() : settings(current);
      settings.setAll(metadata);
      String title =
          string(
              settings.path("title").isMissingNode()
                  ? json.getNodeFactory().textNode("")
                  : settings.get("title"),
              180);
      String description =
          settings.has("description") ? string(settings.get("description"), 5_000) : "";
      String canonical = canonical(settings.get("canonicalUrlOverride"));
      String[] tags = tags(settings);
      int theme =
          settings.has("readerThemeCode") ? integer(settings.get("readerThemeCode"), 1, 6) : 1;
      optionalBoolean(settings, "wide");
      UUID thumbnail =
          settings.hasNonNull("thumbnailAssetId") ? uuid(settings.get("thumbnailAssetId")) : null;
      var checked = new HashSet<>(references);
      if (thumbnail != null) {
        checked.add(thumbnail);
      }
      verifyAssets(connection, author, checked);
      replaceAssetLinks(connection, author, postId, references);
      updateDraft(
          connection,
          author,
          postId,
          title,
          description,
          canonical,
          tags,
          theme,
          settings.path("wide").asBoolean(),
          thumbnail,
          format,
          json.writeValueAsString(blocks));
      try (var update =
          connection.prepareStatement(
              "UPDATE posts SET revision = revision + 1, updated_at = now() WHERE id = ?")) {
        update.setObject(1, postId);
        update.executeUpdate();
      }
      return posts.read(connection, author, postId);
    }
  }

  private ObjectNode settings(PostService.Draft current) {
    return json.createObjectNode()
        .put("title", current.title())
        .put("description", current.description())
        .put("canonicalUrlOverride", current.canonicalUrlOverride())
        .put(
            "thumbnailAssetId",
            current.thumbnailAssetId() == null ? null : current.thumbnailAssetId().toString())
        .put("readerThemeCode", current.readerThemeCode())
        .put("wide", current.wide())
        .set("tagLabels", json.valueToTree(current.tagLabels()));
  }

  public static void lockWritable(Connection connection, UUID author, UUID postId, long revision)
      throws SQLException {
    try (var lock =
        connection.prepareStatement(
            "SELECT revision, lifecycle_state_code FROM posts WHERE id = ? AND author_id = ? FOR UPDATE")) {
      lock.setObject(1, postId);
      lock.setObject(2, author);
      try (var row = lock.executeQuery()) {
        if (!row.next() || row.getInt("lifecycle_state_code") == 3) {
          throw new WebApplicationException(404);
        }
        if (row.getLong("revision") != revision) {
          throw new WebApplicationException(412);
        }
        if (row.getInt("lifecycle_state_code") == 2) {
          throw new WebApplicationException(409);
        }
      }
    }
  }

  private static String canonical(JsonNode node) {
    if (node == null || node.isNull()) {
      return null;
    }
    String url = string(node, 2048).strip();
    if (url.isEmpty()) {
      return null;
    }
    uri(url, true);
    require(url.startsWith("https://"));
    return url;
  }

  private static String[] tags(ObjectNode settings) {
    if (!settings.has("tagLabels")) {
      return new String[0];
    }
    JsonNode labels = settings.get("tagLabels");
    require(labels.isArray() && labels.size() <= 5);
    var unique = new HashSet<String>();
    var tags = new ArrayList<String>();
    for (JsonNode node : labels) {
      String label =
          Normalizer.normalize(string(node, 80), Normalizer.Form.NFC)
              .strip()
              .replaceAll("\\s+", " ");
      require(!label.isBlank() && unique.add(label.toLowerCase(Locale.ROOT)));
      tags.add(label);
    }
    return tags.toArray(String[]::new);
  }

  private static void verifyAssets(Connection connection, UUID author, Set<UUID> ids)
      throws SQLException {
    if (ids.isEmpty()) {
      return;
    }
    var list = connection.createArrayOf("uuid", ids.toArray());
    try (var query =
        connection.prepareStatement(
            "SELECT id FROM assets WHERE owner_author_id = ? AND id = ANY(?) ORDER BY id FOR KEY SHARE")) {
      query.setObject(1, author);
      query.setArray(2, list);
      int count = 0;
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          count++;
        }
      }
      require(count == ids.size());
    } finally {
      list.free();
    }
  }

  private static void replaceAssetLinks(
      Connection connection, UUID author, UUID postId, Set<UUID> ids) throws SQLException {
    var list = connection.createArrayOf("uuid", ids.toArray());
    try (var remove =
            connection.prepareStatement(
                "DELETE FROM draft_assets WHERE post_id = ? AND NOT (asset_id = ANY(?))");
        var add =
            connection.prepareStatement(
                """
            INSERT INTO draft_assets (post_id, author_id, asset_id)
            SELECT ?, ?, id FROM unnest(CAST(? AS uuid[])) AS ids(id)
            ON CONFLICT DO NOTHING
            """)) {
      remove.setObject(1, postId);
      remove.setArray(2, list);
      remove.executeUpdate();
      add.setObject(1, postId);
      add.setObject(2, author);
      add.setArray(3, list);
      add.executeUpdate();
    } finally {
      list.free();
    }
  }

  private static void updateDraft(
      Connection connection,
      UUID author,
      UUID postId,
      String title,
      String description,
      String canonical,
      String[] tags,
      int theme,
      boolean wide,
      UUID thumbnail,
      int format,
      String blocks)
      throws SQLException {
    var labels = connection.createArrayOf("text", tags);
    try (var update =
        connection.prepareStatement(
            """
        UPDATE working_drafts SET title = ?, description = ?, canonical_url_override = ?, tag_labels = ?,
            reader_theme_code = ?, wide = ?, thumbnail_asset_id = ?, content_format_version = ?, blocks = CAST(? AS jsonb)
        WHERE post_id = ? AND author_id = ?
        """)) {
      update.setString(1, title);
      update.setString(2, description);
      update.setString(3, canonical);
      update.setArray(4, labels);
      update.setInt(5, theme);
      update.setBoolean(6, wide);
      update.setObject(7, thumbnail);
      update.setInt(8, format);
      update.setString(9, blocks);
      update.setObject(10, postId);
      update.setObject(11, author);
      update.executeUpdate();
    } finally {
      labels.free();
    }
  }
}
