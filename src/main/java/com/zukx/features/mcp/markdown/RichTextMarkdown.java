package com.zukx.features.mcp.markdown;

import com.zukx.features.mcp.McpToolFailure;
import com.zukx.features.mcp.markdown.RichText.Element;
import com.zukx.features.mcp.markdown.RichText.Node;
import com.zukx.features.mcp.markdown.RichText.Text;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The inline Markdown dialect agents see, one block at a time:
 *
 * <ul>
 *   <li>{@code **bold**}, {@code *italic*}, {@code ~~struck~~}, {@code `code`}, {@code
 *       [label](url)};
 *   <li>inline HTML for what Markdown lacks: {@code <u>}, {@code <small>}, {@code <span
 *       data-size="large">};
 *   <li>{@code __bold__}, {@code _italic_} or the HTML tags {@code <strong>}, {@code <em>}, {@code
 *       <s>}, {@code <code>} where the shorter form would not parse back to the same formatting;
 *   <li>a newline is a line break; a block is never split into paragraphs or other blocks, and
 *       leading spaces on a line are kept.
 * </ul>
 *
 * <p>Characters that would be read as formatting are backslash-escaped, so every export has one
 * reading. {@link #toBlock} is the reverse direction: it accepts this dialect, builds {@code
 * richText} only from the tags above, written as the editor writes them, and leaves all other HTML
 * as text. A caller that gets a block's own Markdown back unchanged should keep the stored values,
 * which may be an older spelling of the same appearance.
 */
public final class RichTextMarkdown {
  /** Character context around a fragment; zero stands for the start or end of the block. */
  private static final char NONE = 0;

  private static final Pattern ENTITY_AFTER_AMPERSAND =
      Pattern.compile("(?:[a-zA-Z][a-zA-Z0-9]*|#\\d+|#[xX][0-9a-fA-F]+);");

  static final int MAX_TEXT = 50_000;
  private static final int MAX_RICH_TEXT = 120_000;

  private RichTextMarkdown() {}

  /** What a text block stores; {@code richText} is null when there is no formatting. */
  public record Content(String text, String richText) {}

  /** The stored form of one block's inline Markdown. */
  public static Content toBlock(String markdown) {
    String source = lineFeeds(markdown);
    if (source.indexOf(0) >= 0) {
      throw new McpToolFailure("VALIDATION_FAILED", "Text cannot contain a NUL character.");
    }
    // Longer than any block could need, so there is no point in reading it.
    if (source.length() > 2 * MAX_RICH_TEXT) {
      throw tooLong();
    }
    var nodes = RichText.normalize(InlineParser.parse(source));
    String text = RichText.plainText(nodes);
    String markup = RichText.write(nodes);
    String richText = markup.equals(RichText.escapeText(text)) ? null : markup;
    if (text.codePointCount(0, text.length()) > MAX_TEXT
        || (richText != null && richText.codePointCount(0, richText.length()) > MAX_RICH_TEXT)) {
      throw tooLong();
    }
    return new Content(text, richText);
  }

  private static McpToolFailure tooLong() {
    return new McpToolFailure(
        "VALIDATION_FAILED",
        "A block holds at most " + MAX_TEXT + " characters. Split it into several blocks.");
  }

  /**
   * Markdown for a text block. As in the editor, {@code text} is the truth: {@code richText} is
   * used only while its characters still match it.
   */
  public static String fromBlock(String text, String richText) {
    String plain = lineFeeds(text);
    if (richText != null && !richText.isEmpty()) {
      var nodes = RichText.parse(lineFeeds(richText));
      if (RichText.plainText(nodes).equals(plain)) {
        var markdown = new StringBuilder();
        render(RichText.normalize(nodes), markdown, NONE);
        return markdown.toString();
      }
    }
    return escape(plain);
  }

  /** Markdown that reads as exactly this text, with no formatting. */
  public static String escape(String text) {
    var markdown = new StringBuilder();
    escape(lineFeeds(text), markdown);
    return markdown.toString();
  }

  private static String lineFeeds(String value) {
    return value == null ? "" : value.replace("\r\n", "\n").replace('\r', '\n');
  }

  private static void render(List<Node> nodes, StringBuilder out, char after) {
    for (int i = 0; i < nodes.size(); i++) {
      if (nodes.get(i) instanceof Text text) {
        escape(text.value(), out);
      } else {
        char next = i + 1 < nodes.size() ? firstCharacter(nodes.get(i + 1)) : after;
        element((Element) nodes.get(i), out, next);
      }
    }
  }

  private static void element(Element element, StringBuilder out, char after) {
    switch (element.tag()) {
      case STRONG -> emphasis(element, out, after, "**", "__");
      case EM -> emphasis(element, out, after, "*", "_");
      case STRIKE -> emphasis(element, out, after, "~~");
      case CODE -> code(element, out);
      case LINK -> link(element, out);
      case SMALL, UNDERLINE -> html(element, out, "<" + element.tag().html + ">");
      case LARGE -> html(element, out, "<span data-size=\"large\">");
    }
  }

  /** Uses the first marker that will parse here, and the HTML tag if none will. */
  private static void emphasis(Element element, StringBuilder out, char after, String... markers) {
    String inner = inside(element, markers[0].charAt(0), markers[0].charAt(0));
    char before = out.isEmpty() ? NONE : out.charAt(out.length() - 1);
    for (String marker : markers) {
      if (parses(marker.charAt(0), before, inner, after, endsUnescaped(out, marker.charAt(0)))) {
        out.append(marker).append(inner).append(marker);
        return;
      }
    }
    out.append('<').append(element.tag().html).append('>').append(inner);
    out.append("</").append(element.tag().html).append('>');
  }

  /** CommonMark's flanking rules, plus no two runs of one marker character touching. */
  private static boolean parses(
      char marker, char before, String inner, char after, boolean runsIntoBefore) {
    char first = inner.charAt(0);
    char last = inner.charAt(inner.length() - 1);
    if (runsIntoBefore
        || after == marker
        || first == marker
        || (last == marker && !escaped(inner, inner.length() - 1))) {
      return false;
    }
    boolean opens = leftFlanking(before, first);
    boolean closes = rightFlanking(last, after);
    if (marker == '_') {
      opens &= !rightFlanking(before, first) || punctuation(before);
      closes &= !leftFlanking(last, after) || punctuation(after);
    }
    return opens && closes;
  }

  static boolean leftFlanking(char previous, char next) {
    return !space(next) && (!punctuation(next) || space(previous) || punctuation(previous));
  }

  static boolean rightFlanking(char previous, char next) {
    return !space(previous) && (!punctuation(previous) || space(next) || punctuation(next));
  }

  private static boolean space(char c) {
    return c == NONE || c == '\n' || c == '\t' || c == '\f' || Character.isSpaceChar(c);
  }

  static boolean punctuation(char c) {
    return switch (Character.getType(c)) {
      case Character.CONNECTOR_PUNCTUATION,
              Character.DASH_PUNCTUATION,
              Character.START_PUNCTUATION,
              Character.END_PUNCTUATION,
              Character.INITIAL_QUOTE_PUNCTUATION,
              Character.FINAL_QUOTE_PUNCTUATION,
              Character.OTHER_PUNCTUATION,
              Character.MATH_SYMBOL,
              Character.CURRENCY_SYMBOL,
              Character.MODIFIER_SYMBOL,
              Character.OTHER_SYMBOL ->
          true;
      default -> false;
    };
  }

  private static boolean endsUnescaped(CharSequence value, char c) {
    int last = value.length() - 1;
    return last >= 0 && value.charAt(last) == c && !escaped(value, last);
  }

  private static boolean escaped(CharSequence value, int index) {
    int backslashes = 0;
    for (int i = index - 1; i >= 0 && value.charAt(i) == '\\'; i--) {
      backslashes++;
    }
    return backslashes % 2 == 1;
  }

  /** The element's content, rendered knowing which characters will surround it. */
  private static String inside(Element element, char before, char after) {
    var inner = new StringBuilder().append(before);
    render(element.children(), inner, after);
    return inner.substring(1);
  }

  private static void code(Element element, StringBuilder out) {
    String text = RichText.plainText(element.children());
    boolean plain = element.children().stream().allMatch(Text.class::isInstance);
    // A code span cannot hold other formatting and would turn a line break into a space. An
    // unescaped "]:" could turn a link's line into a reference definition.
    if (!plain || text.indexOf('\n') >= 0 || text.contains("]:") || endsUnescaped(out, '`')) {
      html(element, out, "<code>");
      return;
    }
    int longest = 0;
    int run = 0;
    for (char c : text.toCharArray()) {
      run = c == '`' ? run + 1 : 0;
      longest = Math.max(longest, run);
    }
    String fence = "`".repeat(longest + 1);
    boolean padded =
        text.startsWith("`")
            || text.endsWith("`")
            || (text.startsWith(" ") && text.endsWith(" ") && !text.isBlank());
    String pad = padded ? " " : "";
    out.append(fence).append(pad).append(text).append(pad).append(fence);
  }

  private static void link(Element element, StringBuilder out) {
    String label = inside(element, '[', ']');
    // "![" would start an image.
    if (endsUnescaped(out, '!')) {
      out.insert(out.length() - 1, '\\');
    }
    String url = destination(element.href());
    out.append('[').append(label).append("](").append(url).append(')');
  }

  private static String destination(String href) {
    var url = new StringBuilder();
    for (int i = 0; i < href.length(); i++) {
      char c = href.charAt(i);
      if (c == '\\' || (c == '&' && entityFollows(href, i))) {
        url.append('\\');
      }
      url.append(c);
    }
    return href.indexOf('(') >= 0 || href.indexOf(')') >= 0 ? "<" + url + ">" : url.toString();
  }

  private static void html(Element element, StringBuilder out, String openingTag) {
    String inner = inside(element, '>', '<');
    out.append(openingTag).append(inner).append("</").append(element.tag().html).append('>');
  }

  /** What the next node will begin with, as far as the marker before it is concerned. */
  private static char firstCharacter(Node node) {
    if (node instanceof Element element) {
      return switch (element.tag()) {
        case STRONG, EM -> '*';
        case STRIKE -> '~';
        case CODE -> '`';
        case LINK -> '[';
        case SMALL, UNDERLINE, LARGE -> '<';
      };
    }
    char first = ((Text) node).value().charAt(0);
    return "\\`*_[]<>~".indexOf(first) >= 0 ? '\\' : first;
  }

  private static void escape(String text, StringBuilder out) {
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if ("\\`*_[]<>~".indexOf(c) >= 0
          || (c == '&' && entityFollows(text, i))
          || startsABlock(text, i, out)) {
        out.append('\\');
      }
      out.append(c);
    }
  }

  private static boolean entityFollows(String value, int ampersand) {
    return ENTITY_AFTER_AMPERSAND.matcher(value).region(ampersand + 1, value.length()).lookingAt();
  }

  /** Whether the character would make its line a heading, list item, rule or table. */
  private static boolean startsABlock(String text, int index, CharSequence out) {
    char c = text.charAt(index);
    if (c == '.' || c == ')') {
      boolean alone = index + 1 == text.length() || " \n".indexOf(text.charAt(index + 1)) >= 0;
      return alone && numbersALine(out);
    }
    // Only these can open a block, so only they are worth looking back and ahead for.
    if ("#+-=|:".indexOf(c) < 0 || !startsALine(out, out.length())) {
      return false;
    }
    int end = text.indexOf('\n', index);
    String rest = text.substring(index, end < 0 ? text.length() : end);
    return switch (c) {
      case '#' -> rest.matches("#{1,6}(?: .*)?");
      case '+' -> rest.length() == 1 || rest.charAt(1) == ' ';
      case '-' -> rest.length() == 1 || rest.charAt(1) == ' ' || delimiterRow(rest);
      case '=' -> rest.strip().chars().allMatch(next -> next == '=');
      case '|', ':' -> delimiterRow(rest);
      default -> false;
    };
  }

  /** The line under a table's header: pipes, colons, spaces and at least one dash. */
  private static boolean delimiterRow(String line) {
    boolean dash = false;
    for (int i = 0; i < line.length(); i++) {
      char c = line.charAt(i);
      if (c == '-') {
        dash = true;
      } else if (c != '|' && c != ':' && c != ' ') {
        return false;
      }
    }
    return dash;
  }

  /** Only spaces between the last line break and {@code end}. */
  private static boolean startsALine(CharSequence out, int end) {
    int i = end - 1;
    while (i >= 0 && out.charAt(i) == ' ') {
      i--;
    }
    return i < 0 || out.charAt(i) == '\n';
  }

  /** Only a number since the start of the line, which a dot would turn into a list marker. */
  private static boolean numbersALine(CharSequence out) {
    int i = out.length() - 1;
    int digits = 0;
    while (i >= 0 && out.charAt(i) >= '0' && out.charAt(i) <= '9') {
      i--;
      digits++;
    }
    return digits > 0 && digits <= 9 && startsALine(out, i + 1);
  }
}
