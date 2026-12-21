package com.zukx.features.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zukx.features.drafts.DraftService;
import com.zukx.features.mcp.markdown.BlockMarkdown;
import com.zukx.features.posts.PostService;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Every change an agent makes to a draft. Each is one save of block operations against the revision
 * the agent read, through the same service the editor uses, so a block or setting it did not name
 * stays as it was. The whole document is never replaced.
 */
@ApplicationScoped
public class McpDraftEditor {
  private static final int MAX_BYTES = 1024 * 1024;
  private static final int MAX_TITLE = 180;

  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @Inject PostService posts;
  @Inject DraftService drafts;
  @Inject McpRateLimiter limiter;

  public record Written(UUID postId, long revision, List<String> changedBlockIds) {}

  public record Created(
      UUID postId, long revision, boolean created, List<String> changedBlockIds) {}

  /** Where a block goes: exactly one of the two. */
  record Place(String afterBlockId, ToolChoices.Position position) {}

  record Settings(
      String title,
      String description,
      List<String> tags,
      String canonicalUrl,
      ToolChoices.Theme theme,
      ToolChoices.Width width,
      String coverAssetId) {}

  /**
   * A new draft, filled if content was given, in one transaction. The post id comes from the
   * account and the request id, so a retry finds the post it already made.
   */
  @Transactional(rollbackOn = Exception.class)
  public Created create(UUID author, String clientRequestId, String title, String markdown)
      throws SQLException, IOException {
    if (clientRequestId.isBlank() || clientRequestId.length() > 200) {
      throw invalid("client_request_id: give a new id of 1 to 200 characters for each new draft.");
    }
    UUID id =
        UUID.nameUUIDFromBytes(
            ("zukx:mcp:create_draft:" + author + ":" + clientRequestId)
                .getBytes(StandardCharsets.UTF_8));
    var existing = existing(author, id);
    if (existing != null) {
      return existing;
    }
    if (title != null) {
      AgentBlocks.checked("title", title, MAX_TITLE);
    }
    List<ObjectNode> blocks = markdown == null ? List.of() : BlockMarkdown.parse(markdown);
    blocks.forEach(block -> block.put("id", UUID.randomUUID().toString()));
    ownImages(author, blocks);
    withinLimits(blocks);
    limiter.check(author, McpRateLimiter.Kind.NEW_DRAFT);

    var draft = posts.create(author, id, null, 0);
    var placeholder = draft.blocks().path(0).path("id").asText();
    if (draft.revision() != 1) {
      // A concurrent call with the same request id got there first.
      return new Created(id, draft.revision(), false, List.of());
    }
    if (blocks.isEmpty() && (title == null || title.isEmpty())) {
      return new Created(id, 1, true, List.of(placeholder));
    }
    ArrayNode operations = json.createArrayNode();
    var changed = new ArrayList<String>();
    if (!blocks.isEmpty()) {
      operations.addObject().put("op", "delete").put("id", placeholder);
      for (ObjectNode block : blocks) {
        String blockId = block.path("id").asText();
        operations
            .addObject()
            .put("op", "insert")
            .put("id", blockId)
            .put("position", "end")
            .set("block", block);
        changed.add(blockId);
      }
    } else {
      changed.add(placeholder);
    }
    ObjectNode metadata = title == null ? null : json.createObjectNode().put("title", title);
    var saved = save(author, id, 1, operations, metadata, changed);
    return new Created(id, saved.revision(), true, saved.changedBlockIds());
  }

  private Created existing(UUID author, UUID id) throws SQLException {
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement(
                "SELECT revision, lifecycle_state_code FROM posts"
                    + " WHERE id = ? AND author_id = ?")) {
      query.setObject(1, id);
      query.setObject(2, author);
      try (var row = query.executeQuery()) {
        if (!row.next()) {
          return null;
        }
        if (row.getInt("lifecycle_state_code") == 3) {
          throw new McpToolFailure(
              "CONFLICT",
              "That client_request_id made a post that has since been deleted. Use a new one.");
        }
        return new Created(id, row.getLong("revision"), false, List.of());
      }
    }
  }

  /** Fails as {@link #insert} would for this post, revision and place, without changing it. */
  void requireInsertable(UUID author, UUID post, long revision, Place place)
      throws SQLException, IOException {
    check(place, open(author, post, revision));
  }

  /** Inserts the blocks, which already have ids, in order at one place. */
  Written insert(UUID author, UUID post, long revision, Place place, List<ObjectNode> blocks)
      throws SQLException, IOException {
    var current = open(author, post, revision);
    check(place, current);
    var resulting = new ArrayList<JsonNode>();
    current.values().forEach(resulting::add);
    resulting.addAll(blocks);
    withinLimits(resulting);
    ownImages(author, blocks);
    ArrayNode operations = json.createArrayNode();
    var changed = new ArrayList<String>();
    String previous = null;
    for (ObjectNode block : blocks) {
      String id = block.path("id").asText();
      ObjectNode operation = operations.addObject().put("op", "insert").put("id", id);
      operation.set("block", block);
      at(operation, previous == null ? place : new Place(previous, null));
      previous = id;
      changed.add(id);
    }
    return save(author, post, revision, operations, null, changed);
  }

  Written update(
      UUID author,
      UUID post,
      long revision,
      String blockId,
      BlockType type,
      AgentBlocks.Fields fields)
      throws SQLException, IOException {
    var current = open(author, post, revision);
    ObjectNode stored = find(current, "block_id", blockId);
    if (type == null && fields.isEmpty()) {
      throw invalid("Nothing to change: give type or at least one content field.");
    }
    ObjectNode updated = AgentBlocks.update(stored, type, fields);
    ObjectNode changes = json.createObjectNode();
    updated
        .properties()
        .forEach(
            field -> {
              if (!field.getValue().equals(stored.get(field.getKey()))) {
                changes.set(field.getKey(), field.getValue());
              }
            });
    stored
        .fieldNames()
        .forEachRemaining(
            name -> {
              if (!updated.has(name)) {
                changes.putNull(name);
              }
            });
    if (changes.isEmpty()) {
      return new Written(post, revision, List.of());
    }
    var resulting = new LinkedHashMap<>(current);
    resulting.put(blockId, updated);
    withinLimits(resulting.values());
    if (changes.has("assetId")) {
      ownImages(author, List.of(updated));
    }
    ArrayNode operations = json.createArrayNode();
    operations.addObject().put("op", "update").put("id", blockId).set("changes", changes);
    return save(author, post, revision, operations, null, List.of(blockId));
  }

  Written move(UUID author, UUID post, long revision, String blockId, Place place)
      throws SQLException, IOException {
    var current = open(author, post, revision);
    find(current, "block_id", blockId);
    check(place, current);
    if (blockId.equals(place.afterBlockId())) {
      throw invalid("after_block_id: a block cannot be moved after itself.");
    }
    var order = new ArrayList<>(current.keySet());
    var moved = new ArrayList<>(order);
    moved.remove(blockId);
    int to =
        place.position() == ToolChoices.Position.START
            ? 0
            : place.position() == ToolChoices.Position.END
                ? moved.size()
                : moved.indexOf(place.afterBlockId()) + 1;
    moved.add(to, blockId);
    if (moved.equals(order)) {
      return new Written(post, revision, List.of());
    }
    ArrayNode operations = json.createArrayNode();
    at(operations.addObject().put("op", "move").put("id", blockId), place);
    return save(author, post, revision, operations, null, List.of(blockId));
  }

  Written delete(UUID author, UUID post, long revision, String blockId)
      throws SQLException, IOException {
    var current = open(author, post, revision);
    find(current, "block_id", blockId);
    if (current.size() == 1) {
      throw invalid("A post keeps at least one block; change this one with update_block.");
    }
    ArrayNode operations = json.createArrayNode();
    operations.addObject().put("op", "delete").put("id", blockId);
    return save(author, post, revision, operations, null, List.of(blockId));
  }

  Written settings(UUID author, UUID post, long revision, Settings settings)
      throws SQLException, IOException {
    var draft = draft(author, post, revision);
    if (settings.equals(new Settings(null, null, null, null, null, null, null))) {
      throw invalid("Nothing to change: give at least one setting.");
    }
    ObjectNode metadata = json.createObjectNode();
    if (settings.title() != null && !settings.title().equals(draft.title())) {
      metadata.put("title", AgentBlocks.checked("title", settings.title(), MAX_TITLE));
    }
    if (settings.description() != null && !settings.description().equals(draft.description())) {
      metadata.put(
          "description", AgentBlocks.checked("description", settings.description(), 5_000));
    }
    if (settings.tags() != null) {
      var tags = tags(settings.tags());
      if (!tags.equals(draft.tagLabels())) {
        tags.forEach(metadata.putArray("tagLabels")::add);
      }
    }
    if (settings.canonicalUrl() != null) {
      String url = canonical(settings.canonicalUrl());
      if (!java.util.Objects.equals(url, draft.canonicalUrlOverride())) {
        metadata.put("canonicalUrlOverride", url);
      }
    }
    if (settings.theme() != null
        && settings.theme() != ToolChoices.Theme.of(draft.readerThemeCode())) {
      metadata.put("readerThemeCode", settings.theme().code);
    }
    if (settings.width() != null && (settings.width() == ToolChoices.Width.WIDE) != draft.wide()) {
      metadata.put("wide", settings.width() == ToolChoices.Width.WIDE);
    }
    if (settings.coverAssetId() != null) {
      UUID cover =
          settings.coverAssetId().isEmpty()
              ? null
              : UUID.fromString(AgentBlocks.assetId("cover_asset_id", settings.coverAssetId()));
      if (!java.util.Objects.equals(cover, draft.thumbnailAssetId())) {
        if (cover != null) {
          own(author, "cover_asset_id", Set.of(cover));
        }
        metadata.put("thumbnailAssetId", cover == null ? null : cover.toString());
      }
    }
    if (metadata.isEmpty()) {
      return new Written(post, revision, List.of());
    }
    return save(author, post, revision, json.createArrayNode(), metadata, List.of());
  }

  private static List<String> tags(List<String> given) {
    var unique = new HashSet<String>();
    var tags = new ArrayList<String>();
    for (String raw : given) {
      String label =
          Normalizer.normalize(AgentBlocks.checked("tags", raw, 80), Normalizer.Form.NFC)
              .strip()
              .replaceAll("\\s+", " ");
      if (label.isBlank() || !unique.add(label.toLowerCase(Locale.ROOT))) {
        throw invalid("tags: each tag needs words and can appear only once.");
      }
      tags.add(label);
    }
    if (tags.size() > 5) {
      throw invalid("tags: at most 5.");
    }
    return tags;
  }

  /** Null clears the override. */
  private static String canonical(String given) {
    String url = AgentBlocks.checked("canonical_url", given.strip(), 2_048);
    if (url.isEmpty()) {
      return null;
    }
    try {
      URI parsed = URI.create(url);
      if (url.startsWith("https://") && parsed.getHost() != null && parsed.getUserInfo() == null) {
        return url;
      }
    } catch (IllegalArgumentException malformed) {
      // Refused below, like any other address that is not usable.
    }
    throw invalid("canonical_url: give a full https:// address, or an empty string to clear it.");
  }

  /** The draft, only if it is still the version the agent read. */
  private PostService.Draft draft(UUID author, UUID post, long revision)
      throws SQLException, IOException {
    PostService.Draft draft;
    try (var connection = database.getConnection()) {
      // Another author's post is not found, before anything else is said about it.
      draft = posts.read(connection, author, post);
    }
    if ("archived".equals(draft.status())) {
      throw new McpToolFailure(
          "CONFLICT", "This post is archived. The author has to restore it in ZUKX first.");
    }
    if (draft.revision() != revision) {
      throw new McpToolFailure("STALE_REVISION", McpToolCalls.STALE_REVISION);
    }
    return draft;
  }

  private LinkedHashMap<String, ObjectNode> open(UUID author, UUID post, long revision)
      throws SQLException, IOException {
    var blocks = new LinkedHashMap<String, ObjectNode>();
    draft(author, post, revision)
        .blocks()
        .forEach(block -> blocks.put(block.path("id").asText(), (ObjectNode) block));
    return blocks;
  }

  private static ObjectNode find(
      LinkedHashMap<String, ObjectNode> blocks, String argument, String id) {
    ObjectNode block = blocks.get(id);
    if (block == null) {
      throw invalid(argument + ": no block of this post has that id; call get_post.");
    }
    return block;
  }

  private static void check(Place place, LinkedHashMap<String, ObjectNode> blocks) {
    if ((place.afterBlockId() == null) == (place.position() == null)) {
      throw invalid("Give exactly one of after_block_id or position.");
    }
    if (place.afterBlockId() != null) {
      find(blocks, "after_block_id", place.afterBlockId());
    }
  }

  private static void at(ObjectNode operation, Place place) {
    if (place.afterBlockId() == null) {
      operation.put("position", place.position().value());
    } else {
      operation.put("afterId", place.afterBlockId());
    }
  }

  private void withinLimits(Iterable<? extends JsonNode> blocks) throws JsonProcessingException {
    ArrayNode document = json.createArrayNode();
    blocks.forEach(document::add);
    if (document.size() > BlockMarkdown.MAX_BLOCKS) {
      throw invalid("A post holds at most " + BlockMarkdown.MAX_BLOCKS + " blocks.");
    }
    if (json.writeValueAsBytes(document).length > MAX_BYTES) {
      throw tooLarge();
    }
  }

  private void ownImages(UUID author, List<ObjectNode> blocks) throws SQLException {
    var ids = new HashSet<UUID>();
    blocks.forEach(
        block -> {
          if (block.hasNonNull("assetId")) {
            ids.add(UUID.fromString(block.get("assetId").asText()));
          }
        });
    if (!ids.isEmpty()) {
      own(author, "asset_id", ids);
    }
  }

  private void own(UUID author, String argument, Set<UUID> ids) throws SQLException {
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement(
                "SELECT count(*) FROM assets WHERE owner_author_id = ? AND id = ANY(?)")) {
      query.setObject(1, author);
      query.setArray(2, connection.createArrayOf("uuid", ids.toArray()));
      try (var row = query.executeQuery()) {
        row.next();
        if (row.getInt(1) != ids.size()) {
          throw invalid(argument + ": you have no image with that id. Upload the image first.");
        }
      }
    }
  }

  private Written save(
      UUID author,
      UUID post,
      long revision,
      ArrayNode operations,
      ObjectNode metadata,
      List<String> changed)
      throws SQLException, IOException {
    ObjectNode request = json.createObjectNode().put("contentFormatVersion", 1);
    request.set("operations", operations);
    if (metadata != null) {
      request.set("metadata", metadata);
    }
    if (json.writeValueAsBytes(request).length > MAX_BYTES) {
      throw tooLarge();
    }
    var saved = drafts.save(author, post, revision, request, false);
    return new Written(post, saved.revision(), changed);
  }

  private static McpToolFailure tooLarge() {
    return invalid("The post would be larger than 1 MB. Send less, or split it into more posts.");
  }

  private static McpToolFailure invalid(String message) {
    return new McpToolFailure("VALIDATION_FAILED", message);
  }
}
