package com.zukx.features.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zukx.features.mcp.markdown.RichTextMarkdown;
import com.zukx.features.publishing.PublicationService.PostDetail;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** What tools return about a post: the editor's data, with rich text as Markdown. */
final class McpPostViews {
  private McpPostViews() {}

  record Post(
      UUID id,
      long revision,
      String status,
      boolean hasUnpublishedChanges,
      String slug,
      String publicUrl,
      OffsetDateTime firstPublishedAt,
      Integer featuredPosition,
      Settings settings,
      List<ObjectNode> blocks) {}

  record Settings(
      String title,
      String description,
      List<String> tags,
      String canonicalUrl,
      String theme,
      String width,
      UUID coverAssetId) {}

  static Post post(PostDetail detail) {
    var draft = detail.draft();
    var live = detail.publication();
    var blocks = new ArrayList<ObjectNode>();
    draft.blocks().forEach(block -> blocks.add(block(block)));
    return new Post(
        draft.id(),
        draft.revision(),
        draft.status(),
        live != null && detail.pendingReaderChanges(),
        draft.slug(),
        live == null ? null : live.publicUrl(),
        draft.firstPublishedAt(),
        draft.featuredPosition(),
        new Settings(
            draft.title(),
            draft.description(),
            draft.tagLabels(),
            draft.canonicalUrlOverride(),
            theme(draft.readerThemeCode()),
            draft.wide() ? "wide" : "normal",
            draft.thumbnailAssetId()),
        blocks);
  }

  /** The reader palettes, by the codes the editor stores; unknown codes render as monochrome. */
  private static String theme(int code) {
    return switch (code) {
      case 1 -> "green";
      case 3 -> "blue";
      default -> "monochrome";
    };
  }

  private static ObjectNode block(JsonNode stored) {
    String type = stored.path("type").asText();
    ObjectNode view = JsonNodeFactory.instance.objectNode();
    view.set("id", stored.get("id"));
    view.put("type", type);
    switch (type) {
      case "table" -> copy(stored, view, "rows");
      case "divider" -> {
        // Nothing but its place in the article.
      }
      case "image" -> copy(stored, view, "assetId", "alt", "decorative");
      case "url-embed" -> copy(stored, view, "url");
      case "html-embed" -> {
        copy(stored, view, "html");
        view.put("scriptsEnabled", stored.path("scripts").asBoolean());
        copy(stored, view, "height");
      }
      default -> {
        String text = stored.path("text").asText();
        if (type.equals("code")) {
          view.put("text", text);
        } else {
          view.put(
              "markdown", RichTextMarkdown.fromBlock(text, stored.path("richText").textValue()));
        }
        copy(stored, view, "alignment", "dropCap");
        if (type.equals("private-note") || type.equals("tk-reminder")) {
          view.put("shownToReaders", false);
        }
      }
    }
    return view;
  }

  private static void copy(JsonNode from, ObjectNode to, String... fields) {
    for (String field : fields) {
      if (from.hasNonNull(field)) {
        to.set(field, from.get(field));
      }
    }
  }
}
