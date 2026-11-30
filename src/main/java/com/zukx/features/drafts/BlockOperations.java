package com.zukx.features.drafts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.WebApplicationException;
import java.net.URI;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.UUID;

final class BlockOperations {
  private static final Set<String> TEXT =
      Set.of(
          "text",
          "heading",
          "subheading",
          "subtitle",
          "kicker",
          "block-quote",
          "pull-quote",
          "bulleted-list",
          "numbered-list",
          "code",
          "private-note",
          "tk-reminder");
  private static final Set<String> TYPES =
      Set.of("table", "divider", "image", "url-embed", "html-embed");
  private static final Set<String> TEXT_FIELDS =
      Set.of("id", "type", "text", "richText", "alignment", "dropCap");
  private static final Set<String> ALIGN = Set.of("left", "center", "right");

  private BlockOperations() {}

  static ArrayNode apply(JsonNode original, JsonNode operations) {
    require(operations.isArray() && operations.size() <= 512);
    var blocks = new LinkedHashMap<String, ObjectNode>();
    original.forEach(node -> blocks.put(id(node.get("id")), ((ObjectNode) node).deepCopy()));
    for (JsonNode operation : operations) {
      var op = object(operation);
      String name = string(op.get("op"), 8);
      String id = id(op.get("id"));
      switch (name) {
        case "insert" -> {
          fields(op, Set.of("op", "id", "block", "afterId", "position"));
          ObjectNode block = object(op.get("block")).deepCopy();
          require(id.equals(id(block.get("id"))) && !blocks.containsKey(id));
          place(blocks, id, block, op);
        }
        case "update" -> {
          fields(op, Set.of("op", "id", "changes"));
          require(blocks.containsKey(id));
          ObjectNode changes = object(op.get("changes"));
          require(!changes.has("id"));
          changes
              .properties()
              .forEach(
                  field -> {
                    if (field.getValue().isNull()) {
                      blocks.get(id).remove(field.getKey());
                    } else {
                      blocks.get(id).set(field.getKey(), field.getValue());
                    }
                  });
        }
        case "move" -> {
          fields(op, Set.of("op", "id", "afterId", "position"));
          ObjectNode moving = blocks.remove(id);
          require(moving != null);
          place(blocks, id, moving, op);
        }
        case "delete" -> {
          fields(op, Set.of("op", "id"));
          require(blocks.remove(id) != null);
        }
        default -> throw invalid();
      }
    }
    ArrayNode result = JsonNodeFactory.instance.arrayNode();
    blocks.values().forEach(result::add);
    return result;
  }

  private static void place(
      LinkedHashMap<String, ObjectNode> blocks, String id, ObjectNode block, ObjectNode operation) {
    JsonNode after = operation.get("afterId");
    JsonNode position = operation.get("position");
    require((after != null) != (position != null));
    if (position != null) {
      switch (string(position, 5)) {
        case "start" -> blocks.putFirst(id, block);
        case "end" -> blocks.putLast(id, block);
        default -> throw invalid();
      }
      return;
    }
    if (after.isNull()) {
      blocks.putFirst(id, block);
      return;
    }
    String anchor = id(after);
    require(!id.equals(anchor) && blocks.containsKey(anchor));
    var reordered = new LinkedHashMap<String, ObjectNode>();
    blocks.forEach(
        (key, value) -> {
          reordered.put(key, value);
          if (key.equals(anchor)) {
            reordered.put(id, block);
          }
        });
    blocks.clear();
    blocks.putAll(reordered);
  }

  static Set<UUID> validate(JsonNode document) {
    require(document != null && document.isArray() && document.size() <= 400);
    var ids = new HashSet<String>();
    var references = new HashSet<UUID>();
    for (JsonNode node : document) {
      ObjectNode block = object(node);
      require(ids.add(id(block.get("id"))));
      String type = string(block.get("type"), 24);
      require(TEXT.contains(type) || TYPES.contains(type));
      if (TEXT.contains(type)) {
        fields(block, TEXT_FIELDS);
        optionalString(block, "text", 50_000);
        optionalString(block, "richText", 120_000);
        if (block.has("alignment")) {
          require(ALIGN.contains(string(block.get("alignment"), 6)));
        }
        if (block.has("dropCap")) {
          require(type.equals("text") && block.get("dropCap").isBoolean());
        }
        continue;
      }
      switch (type) {
        case "divider" -> fields(block, Set.of("id", "type"));
        case "table" -> table(block);
        case "image" -> image(block, references);
        case "url-embed" -> {
          fields(block, Set.of("id", "type", "url"));
          if (block.has("url")) {
            String url = string(block.get("url"), 2048);
            if (!url.isBlank()) {
              uri(url, false);
            }
          }
        }
        case "html-embed" -> {
          fields(block, Set.of("id", "type", "html", "scripts", "height"));
          optionalString(block, "html", 100_000);
          optionalBoolean(block, "scripts");
          if (block.has("height")) {
            integer(block.get("height"), 80, 1200);
          }
        }
        default -> throw invalid();
      }
    }
    return references;
  }

  private static void table(ObjectNode block) {
    fields(block, Set.of("id", "type", "rows"));
    JsonNode rows = block.path("rows");
    require(rows.isArray() && !rows.isEmpty() && rows.size() <= 50);
    int width = rows.get(0).size();
    require(width >= 1 && width <= 20);
    for (JsonNode row : rows) {
      require(row.isArray() && row.size() == width);
      row.forEach(cell -> string(cell, 4_000));
    }
  }

  private static void image(ObjectNode block, Set<UUID> references) {
    fields(block, Set.of("id", "type", "assetId", "alt", "decorative"));
    optionalString(block, "alt", 1_000);
    optionalBoolean(block, "decorative");
    if (block.has("assetId")) {
      require(block.path("decorative").asBoolean() || !block.path("alt").asText().isBlank());
      references.add(uuid(block.get("assetId")));
    }
  }

  static void uri(String text, boolean httpsOnly) {
    try {
      URI uri = URI.create(text);
      require(
          uri.getHost() != null
              && uri.getUserInfo() == null
              && uri.getScheme() != null
              && (uri.getScheme().equalsIgnoreCase("https")
                  || (!httpsOnly && uri.getScheme().equalsIgnoreCase("http"))));
    } catch (IllegalArgumentException invalid) {
      throw invalid();
    }
  }

  static UUID uuid(JsonNode node) {
    String value = string(node, 36);
    require(value.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"));
    return UUID.fromString(value);
  }

  static int integer(JsonNode value, int min, int max) {
    require(
        value != null
            && value.isIntegralNumber()
            && value.canConvertToInt()
            && value.intValue() >= min
            && value.intValue() <= max);
    return value.intValue();
  }

  static String string(JsonNode node, int max) {
    require(node != null && node.isTextual());
    String value = node.textValue();
    require(value.indexOf(0) < 0 && value.codePointCount(0, value.length()) <= max);
    return value;
  }

  static void optionalString(ObjectNode node, String name, int max) {
    if (node.has(name)) {
      string(node.get(name), max);
    }
  }

  static void optionalBoolean(ObjectNode node, String name) {
    require(!node.has(name) || node.get(name).isBoolean());
  }

  static ObjectNode object(JsonNode node) {
    require(node instanceof ObjectNode);
    return (ObjectNode) node;
  }

  static void fields(ObjectNode node, Set<String> allowed) {
    require(node.properties().stream().allMatch(field -> allowed.contains(field.getKey())));
  }

  private static String id(JsonNode node) {
    String value = string(node, 100);
    require(value.matches("[A-Za-z0-9_-]+"));
    return value;
  }

  static void require(boolean valid) {
    if (!valid) {
      throw invalid();
    }
  }

  private static WebApplicationException invalid() {
    return new WebApplicationException(422);
  }
}
