package com.zukx.features.publishing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.zukx.features.posts.PostService.Draft;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public record ReaderProjection(
    String title,
    String description,
    JsonNode blocks,
    UUID coverAssetId,
    String canonicalUrlOverride,
    int readerThemeCode,
    boolean wide,
    int contentFormatVersion,
    List<String> tagLabels) {

  public static ReaderProjection from(Draft draft) {
    ArrayNode blocks = JsonNodeFactory.instance.arrayNode();
    for (JsonNode block : draft.blocks()) {
      boolean visible =
          switch (block.path("type").asText()) {
            case "private-note", "tk-reminder" -> false;
            case "image" -> block.hasNonNull("assetId");
            case "url-embed" -> !block.path("url").asText().isBlank();
            case "html-embed" -> !block.path("html").asText().isBlank();
            case "table", "divider" -> true;
            default -> !block.path("text").asText().isBlank();
          };
      if (visible) {
        blocks.add(block);
      }
    }
    return new ReaderProjection(
        draft.title().strip(),
        draft.description().strip(),
        blocks,
        draft.thumbnailAssetId(),
        draft.canonicalUrlOverride(),
        draft.readerThemeCode(),
        draft.wide(),
        draft.contentFormatVersion(),
        draft.tagLabels());
  }

  public String summary() {
    var parts = new ArrayList<String>();
    for (JsonNode block : blocks) {
      var value = block.path("text").asText().strip();
      if (!value.isEmpty()) {
        parts.add(value);
      }
    }
    var text = String.join(" ", parts).replaceAll("(?U)\\s+", " ");
    int size = text.codePointCount(0, text.length());
    return size <= 240
        ? text
        : text.substring(0, text.offsetByCodePoints(0, 239)).stripTrailing() + "…";
  }
}
