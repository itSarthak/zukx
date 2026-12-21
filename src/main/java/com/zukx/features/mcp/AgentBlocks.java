package com.zukx.features.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zukx.features.mcp.markdown.BlockMarkdown;
import com.zukx.features.mcp.markdown.RichTextMarkdown;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Turns a tool's flat arguments into a stored block, within the rules the draft service enforces
 * but with messages that name the argument. A change touches only the fields it was given, and a
 * value that reads the same as the stored one leaves the stored one alone.
 */
final class AgentBlocks {
  private static final int MAX_CODE = 50_000;
  private static final int MAX_ALT = 1_000;
  private static final int MAX_URL = 2_048;
  private static final int MAX_HTML = 100_000;
  private static final Pattern ID =
      Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
  private static final Pattern HEADING = Pattern.compile(" {0,3}#{1,6}(?: .*)?");
  private static final Pattern FENCE = Pattern.compile(" {0,3}(?:`{3,}[^`]*|~{3,}.*)");
  private static final Pattern LIST_MARKER =
      Pattern.compile("(?s) {0,3}(?:[-*+]|[0-9]{1,9}[.)]) .*");
  private static final Pattern QUOTE_MARKER = Pattern.compile("(?s) {0,3}>.*");

  /** The block arguments of a tool; null means the argument was not given. */
  record Fields(
      String markdown,
      ToolChoices.Alignment alignment,
      Boolean dropCap,
      String url,
      String html,
      Integer height,
      String assetId,
      String alt,
      Boolean decorative,
      String tableMarkdown) {

    private Map<String, Object> given() {
      var given = new LinkedHashMap<String, Object>();
      given.put("markdown", markdown);
      given.put("alignment", alignment);
      given.put("drop_cap", dropCap);
      given.put("url", url);
      given.put("html", html);
      given.put("height", height);
      given.put("asset_id", assetId);
      given.put("alt", alt);
      given.put("decorative", decorative);
      given.put("table_markdown", tableMarkdown);
      given.values().removeIf(java.util.Objects::isNull);
      return given;
    }

    boolean isEmpty() {
      return given().isEmpty();
    }
  }

  private AgentBlocks() {}

  /** A new block, with the editor's own defaults for whatever was not given. */
  static ObjectNode create(BlockType type, String id, Fields fields) {
    applicable(type, fields);
    ObjectNode block =
        JsonNodeFactory.instance.objectNode().put("id", id).put("type", type.value());
    switch (type) {
      case TABLE -> {
        ArrayNode rows = block.putArray("rows");
        for (int i = 0; i < 3; i++) {
          rows.addArray().add("").add("").add("");
        }
      }
      case DIVIDER -> {
        // Nothing but its place in the article.
      }
      case IMAGE -> block.put("alt", "").put("decorative", false);
      case URL_EMBED -> block.put("url", "");
      case HTML_EMBED -> block.put("html", "").put("scripts", false).put("height", 250);
      default -> block.put("text", "");
    }
    apply(block, type, fields);
    return block;
  }

  /** The block as it would be after the change; {@code to} is null to keep the type. */
  static ObjectNode update(ObjectNode current, BlockType to, Fields fields) {
    BlockType from = BlockType.of(current.path("type").asText());
    BlockType type = to == null ? from : to;
    ObjectNode block = current.deepCopy();
    if (type != from) {
      if (!from.isText() || !type.isText()) {
        throw invalid(
            "type: a block can only convert between text types ("
                + textTypes()
                + "). Delete this block and insert a new one instead.");
      }
      block.put("type", type.value());
      // Only a plain text block can have a drop cap; the editor drops it too.
      block.remove("dropCap");
      if (type == BlockType.CODE) {
        block.remove("richText");
      }
    }
    applicable(type, fields);
    apply(block, type, fields);
    return block;
  }

  private static void apply(ObjectNode block, BlockType type, Fields fields) {
    if (fields.markdown() != null) {
      words(block, type, fields.markdown());
    }
    if (fields.alignment() != null) {
      block.put("alignment", fields.alignment().value());
    }
    if (fields.dropCap() != null && fields.dropCap() != block.path("dropCap").asBoolean()) {
      block.put("dropCap", fields.dropCap().booleanValue());
    }
    if (fields.tableMarkdown() != null) {
      ArrayNode rows = BlockMarkdown.table(fields.tableMarkdown());
      if (!rows.equals(block.get("rows"))) {
        block.set("rows", rows);
      }
    }
    if (type == BlockType.IMAGE) {
      image(block, fields);
    }
    if (fields.url() != null && !fields.url().equals(block.path("url").textValue())) {
      block.put("url", url(fields.url()));
    }
    if (fields.html() != null) {
      html(block, fields.html());
    }
    if (fields.height() != null) {
      if (fields.height() < 80 || fields.height() > 1200) {
        throw invalid("height: give a number of pixels from 80 to 1200.");
      }
      block.put("height", fields.height().intValue());
    }
  }

  private static void words(ObjectNode block, BlockType type, String markdown) {
    String written = markdown.replace("\r\n", "\n").replace('\r', '\n');
    String text = block.path("text").asText();
    if (type == BlockType.CODE) {
      if (!markdown.equals(text)) {
        block.put("text", checked("markdown", written, MAX_CODE));
        block.remove("richText");
      }
      return;
    }
    // What get_post showed, sent back: keep the stored spelling of the formatting.
    if (written.equals(RichTextMarkdown.fromBlock(text, block.path("richText").textValue()))) {
      return;
    }
    oneBlock(type, written);
    var content = RichTextMarkdown.toBlock(written);
    block.put("text", content.text());
    if (content.richText() == null) {
      block.remove("richText");
    } else {
      block.put("richText", content.richText());
    }
  }

  /** Block markers would be stored as characters, which is never what was meant. */
  private static void oneBlock(BlockType type, String markdown) {
    if (markdown
        .lines()
        .anyMatch(line -> HEADING.matcher(line).matches() || FENCE.matcher(line).matches())) {
      throw invalid(
          "markdown: this is the content of one block. Add headings and code blocks with"
              + " insert_blocks or insert_block, or escape the marker, as in \\#.");
    }
    boolean list = type == BlockType.BULLETED_LIST || type == BlockType.NUMBERED_LIST;
    boolean quote = type == BlockType.BLOCK_QUOTE || type == BlockType.PULL_QUOTE;
    if ((list && LIST_MARKER.matcher(markdown).matches())
        || (quote && QUOTE_MARKER.matcher(markdown).matches())) {
      throw invalid(
          "markdown: write the words without the leading list or quote marker; the block type"
              + " already says what it is.");
    }
  }

  private static void image(ObjectNode block, Fields fields) {
    if (fields.assetId() != null) {
      if (fields.assetId().isEmpty()) {
        block.remove("assetId");
      } else {
        block.put("assetId", assetId("asset_id", fields.assetId()));
      }
    }
    if (fields.alt() != null && !fields.alt().equals(block.path("alt").textValue())) {
      block.put("alt", checked("alt", fields.alt(), MAX_ALT));
    }
    if (fields.decorative() != null
        && fields.decorative() != block.path("decorative").asBoolean()) {
      block.put("decorative", fields.decorative().booleanValue());
    }
    boolean changed =
        fields.assetId() != null || fields.alt() != null || fields.decorative() != null;
    if (changed
        && block.hasNonNull("assetId")
        && !block.path("decorative").asBoolean()
        && block.path("alt").asText().isBlank()) {
      throw invalid("alt: describe the image, or pass decorative=true if it is only decoration.");
    }
  }

  private static String url(String given) {
    String url = given.strip();
    if (url.isEmpty()) {
      return url;
    }
    String refusal = "url: give a full http or https address, with spaces written as %20.";
    checked("url", url, MAX_URL);
    try {
      URI parsed = URI.create(url);
      String scheme = String.valueOf(parsed.getScheme()).toLowerCase(Locale.ROOT);
      if (parsed.getHost() == null
          || parsed.getUserInfo() != null
          || !(scheme.equals("http") || scheme.equals("https"))) {
        throw invalid(refusal);
      }
    } catch (IllegalArgumentException malformed) {
      throw invalid(refusal);
    }
    return url;
  }

  /** The agent writes HTML and CSS; only the author turns scripts on, for the code they saw. */
  private static void html(ObjectNode block, String given) {
    JsonNode stored = block.get("html");
    String written = given.replace("\r\n", "\n");
    if (stored != null && (given.equals(stored.asText()) || written.equals(stored.asText()))) {
      return;
    }
    block.put("html", checked("html", written, MAX_HTML));
    if (block.path("scripts").asBoolean()) {
      block.put("scripts", false);
    }
  }

  static String assetId(String argument, String given) {
    String id = given.strip().toLowerCase(Locale.ROOT);
    if (!ID.matcher(id).matches()) {
      throw invalid(argument + ": use the id of an image you have uploaded.");
    }
    return id;
  }

  static String checked(String argument, String value, int max) {
    if (value.indexOf(0) >= 0) {
      throw invalid(argument + ": the text cannot contain a NUL character.");
    }
    if (value.codePointCount(0, value.length()) > max) {
      throw invalid(argument + ": at most " + max + " characters.");
    }
    return value;
  }

  private static void applicable(BlockType type, Fields fields) {
    List<String> takes =
        switch (type) {
          case TABLE -> List.of("table_markdown");
          case DIVIDER -> List.of();
          case IMAGE -> List.of("asset_id", "alt", "decorative");
          case URL_EMBED -> List.of("url");
          case HTML_EMBED -> List.of("html", "height");
          case TEXT -> List.of("markdown", "alignment", "drop_cap");
          default -> List.of("markdown", "alignment");
        };
    var others = fields.given().keySet().stream().filter(name -> !takes.contains(name)).toList();
    if (!others.isEmpty()) {
      throw invalid(
          String.join(", ", others)
              + " does not apply to a "
              + type.value()
              + " block, which takes "
              + (takes.isEmpty() ? "no content fields." : String.join(", ", takes) + "."));
    }
  }

  private static String textTypes() {
    return java.util.Arrays.stream(BlockType.values())
        .filter(BlockType::isText)
        .map(BlockType::value)
        .collect(Collectors.joining(", "));
  }

  private static McpToolFailure invalid(String message) {
    return new McpToolFailure("VALIDATION_FAILED", message);
  }
}
