package com.zukx.features.mcp.markdown;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zukx.features.mcp.McpToolFailure;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Splits Markdown into the editor's blocks. One construct is one block, a list makes one block per
 * item, and what a block cannot hold is refused with the line it is on rather than dropped. The
 * blocks carry no id; the caller gives them one.
 */
public final class BlockMarkdown {
  public static final int MAX_BLOCKS = 400;
  public static final int MAX_ROWS = 50;
  public static final int MAX_COLUMNS = 20;
  public static final int MAX_CELL = 4_000;
  private static final int MAX_DOCUMENT = 400_000;
  private static final int MAX_ALT = 1_000;

  // Lines are split at newlines only, so "." must match every other character. Repeated groups are
  // avoided throughout: Java matches them recursively and a long line would overflow the stack.
  private static final Pattern FENCE = Pattern.compile("(?s)( {0,3})(`{3,}+(?=[^`]*+$)|~{3,}+).*");
  private static final Pattern HEADING = Pattern.compile("(?s) {0,3}(#{1,6})(?:[ \\t]+(.*))?");
  private static final Pattern CLOSING_HASHES = Pattern.compile("(?:^|[ \\t])#+[ \\t]*$");
  private static final Pattern QUOTE = Pattern.compile("(?s) {0,3}> ?(.*)");
  private static final Pattern ITEM =
      Pattern.compile("(?s) {0,3}([-*+]|([0-9]{1,9})[.)])(?:[ \\t]+(.*))?");
  private static final Pattern INDENTED_ITEM =
      Pattern.compile("(?s)[ \\t]{2,}(?:[-*+]|[0-9]{1,9}[.)])(?:[ \\t].*)?");
  private static final Pattern TASK = Pattern.compile("(?s)\\[[ xX]](?:[ \\t].*)?");
  private static final Pattern DELIMITER_CELL = Pattern.compile(":?-+:?");
  private static final Pattern ASSET =
      Pattern.compile(
          "asset:([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})",
          Pattern.CASE_INSENSITIVE);

  private final String[] lines;
  private final List<ObjectNode> blocks = new ArrayList<>();
  private final List<String> paragraph = new ArrayList<>();
  private int paragraphLine;
  private int line;

  private BlockMarkdown(String markdown) {
    this.lines = markdown.split("\n", -1);
  }

  public static List<ObjectNode> parse(String markdown) {
    if (markdown.length() > MAX_DOCUMENT) {
      throw new McpToolFailure(
          "VALIDATION_FAILED",
          "markdown is too long; send at most " + MAX_DOCUMENT + " characters a call.");
    }
    var parser = new BlockMarkdown(markdown.replace("\r\n", "\n").replace('\r', '\n'));
    parser.read();
    if (parser.blocks.size() > MAX_BLOCKS) {
      throw new McpToolFailure(
          "VALIDATION_FAILED", "A post holds at most " + MAX_BLOCKS + " blocks.");
    }
    return parser.blocks;
  }

  /** The rows of exactly one pipe table, as the table block stores them. */
  public static ArrayNode table(String markdown) {
    var parsed = parse(markdown);
    if (parsed.size() != 1 || !"table".equals(parsed.get(0).path("type").asText())) {
      throw new McpToolFailure(
          "VALIDATION_FAILED",
          "table_markdown: give one pipe table, a header row then a |---| row then the rows.");
    }
    return (ArrayNode) parsed.get(0).get("rows");
  }

  private void read() {
    while (line < lines.length) {
      String current = lines[line];
      if (current.isBlank()) {
        flush();
        line++;
        continue;
      }
      if (!construct(current)) {
        if (paragraph.isEmpty()) {
          if (isReference(current)) {
            throw refusal(line, "Reference links are not supported; write [label](url).");
          }
          paragraphLine = line;
        }
        paragraph.add(current);
        line++;
      }
    }
    flush();
  }

  /** Reads the construct that starts on this line, if it is anything but paragraph text. */
  private boolean construct(String current) {
    Matcher match;
    if ((match = FENCE.matcher(current)).matches()) {
      flush();
      code(match.group(1).length(), match.group(2));
    } else if (isDivider(current)) {
      flush();
      block("divider");
      line++;
    } else if ((match = HEADING.matcher(current)).matches()) {
      flush();
      heading(match.group(1).length(), match.group(2));
    } else if (QUOTE.matcher(current).matches()) {
      flush();
      quote();
    } else if (isImageLine(current)) {
      flush();
      image(current.strip());
    } else if (startsItem(current)) {
      flush();
      item();
    } else if (startsTable(line)) {
      flush();
      table();
    } else {
      return false;
    }
    return true;
  }

  private void code(int indent, String fence) {
    int start = line++;
    var content = new ArrayList<String>();
    var closing = Pattern.compile(" {0,3}" + fence.charAt(0) + "{" + fence.length() + ",}[ \\t]*");
    while (line < lines.length && !closing.matcher(lines[line]).matches()) {
      String written = lines[line++];
      int strip = 0;
      while (strip < indent && strip < written.length() && written.charAt(strip) == ' ') {
        strip++;
      }
      content.add(written.substring(strip));
    }
    if (line == lines.length) {
      throw refusal(start, "The code fence is not closed.");
    }
    line++;
    String text = String.join("\n", content);
    if (text.indexOf(0) >= 0 || text.codePointCount(0, text.length()) > RichTextMarkdown.MAX_TEXT) {
      throw refusal(start, "A block holds at most " + RichTextMarkdown.MAX_TEXT + " characters.");
    }
    block("code").put("text", text);
  }

  private void heading(int level, String content) {
    if (level > 2) {
      throw refusal(
          line, "There are only two heading levels: # for a heading and ## for a subheading.");
    }
    String text = content == null ? "" : CLOSING_HASHES.matcher(content).replaceFirst("").strip();
    text(level == 1 ? "heading" : "subheading", text, line);
    line++;
  }

  private void quote() {
    int start = line;
    var content = new ArrayList<String>();
    Matcher match;
    while (line < lines.length && (match = QUOTE.matcher(lines[line])).matches()) {
      String inner = match.group(1);
      if (QUOTE.matcher(inner).matches()
          || HEADING.matcher(inner).matches()
          || FENCE.matcher(inner).matches()
          || ITEM.matcher(inner).matches()) {
        throw refusal(line, "A quote holds text only, not lists, headings, code or quotes.");
      }
      content.add(inner);
      line++;
    }
    while (!content.isEmpty() && content.getLast().isBlank()) {
      content.removeLast();
    }
    while (!content.isEmpty() && content.getFirst().isBlank()) {
      content.removeFirst();
    }
    text("block-quote", String.join("\n", content), start);
  }

  private boolean startsItem(String current) {
    var match = ITEM.matcher(current);
    if (!match.matches()) {
      return false;
    }
    // Inside a paragraph, "1986. It began" and a lone "-" are words, as in CommonMark.
    String number = match.group(2);
    return paragraph.isEmpty()
        || (match.group(3) != null && (number == null || Long.parseLong(number) == 1));
  }

  private void item() {
    int start = line;
    var match = ITEM.matcher(lines[line]);
    match.matches();
    String number = match.group(2);
    String type = number == null ? "bulleted-list" : "numbered-list";
    if (number != null
        && Long.parseLong(number) != 1
        && (blocks.isEmpty() || !type.equals(blocks.getLast().path("type").asText()))) {
      throw refusal(line, "The editor numbers every list from 1; start this list with 1.");
    }
    String first = match.group(3) == null ? "" : match.group(3);
    if (TASK.matcher(first).matches()) {
      throw refusal(line, "Task lists are not supported.");
    }
    if (nested(first)) {
      throw refusal(line, "Nested lists, and headings or quotes in a list, are not supported.");
    }
    var content = new ArrayList<String>();
    content.add(first);
    line++;
    while (line < lines.length && continuesItem(lines[line])) {
      content.add(lines[line++].stripLeading());
    }
    if (line < lines.length && INDENTED_ITEM.matcher(lines[line]).matches()) {
      throw refusal(line, "Nested lists are not supported.");
    }
    int next = line;
    while (next < lines.length && lines[next].isBlank()) {
      next++;
    }
    if (next < lines.length && next > line && lines[next].startsWith("  ")) {
      throw refusal(
          next,
          INDENTED_ITEM.matcher(lines[next]).matches()
              ? "Nested lists are not supported."
              : "A list item holds one paragraph; a line break inside it needs no blank line.");
    }
    text(type, String.join("\n", content), start);
  }

  private static boolean nested(String content) {
    return ITEM.matcher(content).matches()
        || HEADING.matcher(content).matches()
        || QUOTE.matcher(content).matches()
        || FENCE.matcher(content).matches();
  }

  /** As in CommonMark, a plain line under an item is still that item. */
  private boolean continuesItem(String next) {
    return !next.isBlank()
        && !INDENTED_ITEM.matcher(next).matches()
        && !ITEM.matcher(next).matches()
        && !isDivider(next)
        && !FENCE.matcher(next).matches()
        && !HEADING.matcher(next).matches()
        && !QUOTE.matcher(next).matches()
        && !isImageLine(next)
        && !startsTable(line);
  }

  private static boolean isImageLine(String current) {
    String written = current.strip();
    if (!written.startsWith("![")) {
      return false;
    }
    int close = closingBracket(written);
    if (close < 0) {
      return false;
    }
    var destination = InlineParser.destination(written, close + 1);
    return destination != null && destination.end() == written.length();
  }

  /** The bracket that closes the alt text of a line starting with {@code ![}. */
  private static int closingBracket(String written) {
    int depth = 0;
    for (int i = 2; i < written.length(); i++) {
      char c = written.charAt(i);
      if (c == '\\') {
        i++;
      } else if (c == '[') {
        depth++;
      } else if (c == ']' && depth-- == 0) {
        return i;
      }
    }
    return -1;
  }

  private void image(String written) {
    int close = closingBracket(written);
    var destination = InlineParser.destination(written, close + 1);
    var asset = ASSET.matcher(destination.url());
    if (!asset.matches() || destination.titled()) {
      throw refusal(
          line,
          "An image is written ![alt](asset:<asset id>) with no title; a picture from the web"
              + " cannot be linked in.");
    }
    var alt = inline(written.substring(2, close), line);
    if (alt.richText() != null) {
      throw refusal(line, "An image's alt text is plain text.");
    }
    if (alt.text().isBlank()) {
      throw refusal(
          line,
          "An image needs alt text that describes it. For a purely decorative image use"
              + " insert_block with decorative=true.");
    }
    if (alt.text().codePointCount(0, alt.text().length()) > MAX_ALT) {
      throw refusal(line, "Alt text holds at most " + MAX_ALT + " characters.");
    }
    block("image")
        .put("assetId", asset.group(1).toLowerCase(Locale.ROOT))
        .put("alt", alt.text())
        .put("decorative", false);
    line++;
  }

  private boolean startsTable(int at) {
    return at + 1 < lines.length && lines[at].indexOf('|') >= 0 && isDelimiterRow(lines[at + 1]);
  }

  /** The |---|---| line under a table's header. */
  private static boolean isDelimiterRow(String row) {
    return indent(row) <= 3
        && row.indexOf('|') >= 0
        && cells(row).stream().allMatch(cell -> DELIMITER_CELL.matcher(cell).matches());
  }

  /** Three or more of one of * - _ and nothing else but spaces. */
  private static boolean isDivider(String current) {
    int start = indent(current);
    if (start > 3 || start == current.length() || "*-_".indexOf(current.charAt(start)) < 0) {
      return false;
    }
    char marker = current.charAt(start);
    int count = 0;
    for (int i = start; i < current.length(); i++) {
      char c = current.charAt(i);
      if (c == marker) {
        count++;
      } else if (c != ' ' && c != '\t') {
        return false;
      }
    }
    return count >= 3;
  }

  /** A {@code [label]: address} definition, which reference links would need. */
  private static boolean isReference(String current) {
    int start = indent(current);
    if (start > 3 || !current.startsWith("[", start)) {
      return false;
    }
    int i = start + 1;
    while (i < current.length() && current.charAt(i) != ']') {
      i += current.charAt(i) == '\\' ? 2 : 1;
    }
    return i > start + 1 && current.startsWith("]:", i) && !current.substring(i + 2).isBlank();
  }

  private static int indent(String current) {
    int spaces = 0;
    while (spaces < current.length() && current.charAt(spaces) == ' ') {
      spaces++;
    }
    return spaces;
  }

  private void table() {
    int start = line;
    var header = cells(lines[line]);
    var delimiters = cells(lines[line + 1]);
    if (lines[line + 1].indexOf(':') >= 0) {
      throw refusal(line + 1, "Column alignment is not supported; write the separator as |---|.");
    }
    if (header.size() != delimiters.size()) {
      throw refusal(line + 1, "The header row and the |---| row have different cell counts.");
    }
    if (header.size() > MAX_COLUMNS) {
      throw refusal(start, "A table holds at most " + MAX_COLUMNS + " columns.");
    }
    ObjectNode block = block("table");
    ArrayNode rows = block.putArray("rows");
    row(rows.addArray(), header, header.size(), start);
    line += 2;
    while (line < lines.length && !lines[line].isBlank() && lines[line].indexOf('|') >= 0) {
      if (rows.size() == MAX_ROWS) {
        throw refusal(line, "A table holds at most " + MAX_ROWS + " rows, the header included.");
      }
      row(rows.addArray(), cells(lines[line]), header.size(), line);
      line++;
    }
  }

  private void row(ArrayNode row, List<String> cells, int width, int at) {
    if (cells.size() > width) {
      throw refusal(at, "This row has more cells than the header.");
    }
    for (String cell : cells) {
      var content = inline(cell, at);
      if (content.richText() != null) {
        throw refusal(
            at, "Table cells hold plain text; remove the formatting or escape it, as in \\*.");
      }
      if (content.text().codePointCount(0, content.text().length()) > MAX_CELL) {
        throw refusal(at, "A table cell holds at most " + MAX_CELL + " characters.");
      }
      row.add(content.text());
    }
    for (int i = cells.size(); i < width; i++) {
      row.add("");
    }
  }

  /** Splits on pipes that are not escaped; the outer pipes of a row are optional. */
  private static List<String> cells(String row) {
    String written = row.strip();
    var cells = new ArrayList<String>();
    var cell = new StringBuilder();
    for (int i = written.startsWith("|") ? 1 : 0; i < written.length(); i++) {
      char c = written.charAt(i);
      if (c == '\\' && i + 1 < written.length()) {
        cell.append(c).append(written.charAt(++i));
      } else if (c == '|') {
        cells.add(cell.toString().strip());
        cell.setLength(0);
      } else {
        cell.append(c);
      }
    }
    if (!cell.toString().isBlank()) {
      cells.add(cell.toString().strip());
    }
    return cells.isEmpty() ? Arrays.asList("") : cells;
  }

  private void flush() {
    if (!paragraph.isEmpty()) {
      text("text", String.join("\n", paragraph), paragraphLine);
      paragraph.clear();
    }
  }

  private void text(String type, String markdown, int at) {
    var content = inline(markdown, at);
    ObjectNode block = block(type).put("text", content.text());
    if (content.richText() != null) {
      block.put("richText", content.richText());
    }
  }

  private static RichTextMarkdown.Content inline(String markdown, int at) {
    return at(at, () -> RichTextMarkdown.toBlock(markdown));
  }

  private static <T> T at(int line, Supplier<T> parse) {
    try {
      return parse.get();
    } catch (McpToolFailure refused) {
      throw refusal(line, refused.getMessage());
    }
  }

  private ObjectNode block(String type) {
    ObjectNode block = JsonNodeFactory.instance.objectNode().put("type", type);
    blocks.add(block);
    return block;
  }

  private static McpToolFailure refusal(int line, String message) {
    return new McpToolFailure("VALIDATION_FAILED", "Line " + (line + 1) + ": " + message);
  }
}
