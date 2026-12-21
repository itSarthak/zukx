package com.zukx.features.mcp.markdown;

import static com.zukx.features.mcp.markdown.RichTextMarkdown.leftFlanking;
import static com.zukx.features.mcp.markdown.RichTextMarkdown.punctuation;
import static com.zukx.features.mcp.markdown.RichTextMarkdown.rightFlanking;

import com.zukx.features.mcp.McpToolFailure;
import com.zukx.features.mcp.markdown.RichText.Element;
import com.zukx.features.mcp.markdown.RichText.Node;
import com.zukx.features.mcp.markdown.RichText.Tag;
import com.zukx.features.mcp.markdown.RichText.Text;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads one block's inline Markdown, the dialect {@link RichTextMarkdown} writes, into the same
 * tree {@link RichText} reads from stored markup. It is CommonMark's inline algorithm, with one
 * difference that matters to a block editor: no whitespace is collapsed or trimmed. Only the tags
 * of the dialect mean anything; all other HTML stays as the characters that were written. One pass
 * over the input, so a hostile string costs no more than a long one.
 */
final class InlineParser {
  private static final int MAX_DEPTH = 32;
  private static final int MAX_TITLE = 2_000;
  private static final Pattern DIALECT_TAG =
      Pattern.compile(
          "<br ?/?>|</?(?:u|s|em|strong|code|small)>|<span data-size=\"large\">|</span>");
  private static final Pattern AUTOLINK = Pattern.compile("<((?i:https?)://[^\\s<>]*)>");
  private static final Pattern ENTITY =
      Pattern.compile(
          "&(amp|lt|gt|quot|apos|nbsp|copy|reg|trade|mdash|ndash|hellip"
              + "|#\\d{1,7}|#[xX][0-9a-fA-F]{1,6});");
  private static final Map<String, String> NAMED =
      Map.ofEntries(
          Map.entry("amp", "&"),
          Map.entry("lt", "<"),
          Map.entry("gt", ">"),
          Map.entry("quot", "\""),
          Map.entry("apos", "'"),
          Map.entry("nbsp", "\u00a0"),
          Map.entry("copy", "\u00a9"),
          Map.entry("reg", "\u00ae"),
          Map.entry("trade", "\u2122"),
          Map.entry("mdash", "\u2014"),
          Map.entry("ndash", "\u2013"),
          Map.entry("hellip", "\u2026"));
  private static final Map<String, Tag> TAGS =
      Map.of(
          "u", Tag.UNDERLINE,
          "s", Tag.STRIKE,
          "em", Tag.EM,
          "strong", Tag.STRONG,
          "code", Tag.CODE,
          "small", Tag.SMALL,
          "span", Tag.LARGE);

  /** A piece of output: literal text, a finished element or a run of emphasis markers. */
  private static final class Item {
    private String text;
    private Element element;
    private int depth;
    private Run run;
    private Item previous;
    private Item next;
  }

  private static final class Run {
    private char marker;
    private int length;
    private int original;
    private boolean opens;
    private boolean closes;
    private Item item;
    private Run previous;
    private Run next;
  }

  /** An opening bracket or tag that is waiting to be closed. */
  private static final class Opener {
    private String tag;
    private Item item;
    private Run runsBefore;
    private boolean image;
    private int order;
  }

  /** Where a link's {@code (destination)} ends, and the address it names. */
  record Destination(int end, String url, boolean titled) {}

  private final String source;
  private final Item head = new Item();
  private Item tail = head;
  private final Run runsHead = new Run();
  private Run runsTail = runsHead;
  private final List<Opener> brackets = new ArrayList<>();
  private final List<Opener> tags = new ArrayList<>();
  private int opened;
  // The newest opening bracket that became a link; any bracket older than it holds that link.
  private int linked;
  private final Map<String, Integer> openTags = new HashMap<>();
  private final StringBuilder pending = new StringBuilder();
  private Map<Integer, List<Integer>> backtickRuns;
  private int position;

  private InlineParser(String source) {
    this.source = source;
  }

  static List<Node> parse(String markdown) {
    var parser = new InlineParser(markdown);
    parser.scan();
    parser.emphasise(parser.runsHead);
    return parser.collect(parser.head, null).nodes;
  }

  private void scan() {
    while (position < source.length()) {
      char c = source.charAt(position);
      switch (c) {
        case '\\' -> backslash();
        case '`' -> code();
        case '<' -> angle();
        case '&' -> entity();
        case '*', '_', '~' -> run(c);
        case '!' -> bang();
        case '[' -> openBracket(false, "[");
        case ']' -> closeBracket();
        default -> {
          pending.append(c);
          position++;
        }
      }
    }
    flush();
  }

  private void backslash() {
    char next = position + 1 < source.length() ? source.charAt(position + 1) : 0;
    if (isAsciiPunctuation(next)) {
      pending.append(next);
      position += 2;
    } else {
      // A backslash before a line break only marks the break, which is kept anyway.
      if (next != '\n') {
        pending.append('\\');
      }
      position++;
    }
  }

  private void code() {
    int length = runLength(position, '`');
    int close = closingBackticks(position + length, length);
    if (close < 0) {
      pending.append(source, position, position + length);
      position += length;
      return;
    }
    String content = source.substring(position + length, close);
    if (content.length() > 2
        && content.startsWith(" ")
        && content.endsWith(" ")
        && !content.isBlank()) {
      content = content.substring(1, content.length() - 1);
    }
    element(Tag.CODE, null, List.of(new Text(content)), 1);
    position = close + length;
  }

  private int closingBackticks(int from, int length) {
    if (backtickRuns == null) {
      backtickRuns = new HashMap<>();
      for (int i = source.indexOf('`'); i >= 0; ) {
        int run = runLength(i, '`');
        backtickRuns.computeIfAbsent(run, key -> new ArrayList<>()).add(i);
        i = source.indexOf('`', i + run);
      }
    }
    List<Integer> starts = backtickRuns.getOrDefault(length, List.of());
    int found = Collections.binarySearch(starts, from);
    int next = found >= 0 ? found : -found - 1;
    return next < starts.size() ? starts.get(next) : -1;
  }

  private void angle() {
    Matcher tag = DIALECT_TAG.matcher(source).region(position, source.length());
    if (tag.lookingAt()) {
      tag(tag.group());
      return;
    }
    Matcher link = AUTOLINK.matcher(source).region(position, source.length());
    if (link.lookingAt()) {
      String label = link.group(1);
      element(Tag.LINK, safe(label), List.of(new Text(label)), 1);
      position = link.end();
      return;
    }
    pending.append('<');
    position++;
  }

  private void tag(String written) {
    position += written.length();
    if (written.startsWith("<br")) {
      pending.append('\n');
      return;
    }
    boolean closing = written.startsWith("</");
    int space = written.indexOf(' ');
    String name = written.substring(closing ? 2 : 1, space < 0 ? written.length() - 1 : space);
    if (!closing) {
      push(name, written, false);
      return;
    }
    if (openTags.getOrDefault(name, 0) == 0) {
      pending.append(written);
      return;
    }
    flush();
    Opener opener = popTag();
    while (!name.equals(opener.tag)) {
      opener = popTag();
    }
    // Anything opened inside and never closed was only text.
    dropAfter(opener.order);
    wrap(opener, TAGS.get(name), null);
  }

  private void openBracket(boolean image, String literal) {
    position += literal.length();
    push(null, literal, image);
  }

  private void bang() {
    if (position + 1 < source.length() && source.charAt(position + 1) == '[') {
      openBracket(true, "![");
    } else {
      pending.append('!');
      position++;
    }
  }

  private void closeBracket() {
    flush();
    Destination destination = brackets.isEmpty() ? null : destination(source, position + 1);
    if (destination == null) {
      if (!brackets.isEmpty()) {
        brackets.removeLast();
      }
      pending.append(']');
      position++;
      return;
    }
    Opener opener = brackets.removeLast();
    if (opener.image) {
      throw refusal(
          "An image cannot sit inside text. Put ![alt](asset:<id>) on its own line in"
              + " insert_blocks, or use insert_block with type image.");
    }
    if (destination.titled()) {
      throw refusal("Link titles are not supported; write [label](url).");
    }
    if (linked > opener.order) {
      throw refusal("A link cannot contain another link.");
    }
    String href = safe(destination.url());
    dropAfter(opener.order);
    linked = opener.order;
    wrap(opener, Tag.LINK, href);
    position = destination.end();
  }

  private static String safe(String url) {
    String href = Links.normalize(url);
    if (href == null) {
      throw refusal("Links must be absolute http or https URLs without a user name or password.");
    }
    return href;
  }

  /** Parses {@code (url)} at {@code from}, or returns null if this is not a link. */
  static Destination destination(String source, int from) {
    if (from >= source.length() || source.charAt(from) != '(') {
      return null;
    }
    int i = skipSpace(source, from + 1);
    var url = new StringBuilder();
    boolean angled = i < source.length() && source.charAt(i) == '<';
    int depth = 0;
    if (angled) {
      i++;
    }
    while (i < source.length()) {
      char c = source.charAt(i);
      if (angled ? c == '>' || c == '<' || c == '\n' : c == ' ' || c == '\n' || c == '\t') {
        break;
      }
      if (c == '\\' && i + 1 < source.length() && isAsciiPunctuation(source.charAt(i + 1))) {
        url.append(source.charAt(i + 1));
        i += 2;
        continue;
      }
      if (c == '&') {
        var entity = ENTITY.matcher(source).region(i, source.length());
        if (entity.lookingAt()) {
          url.append(decode(entity));
          i = entity.end();
          continue;
        }
      }
      if (!angled && c == '(' && ++depth > MAX_DEPTH) {
        return null;
      }
      if (!angled && c == ')' && depth-- == 0) {
        break;
      }
      url.append(c);
      i++;
    }
    if (angled) {
      if (i >= source.length() || source.charAt(i) != '>') {
        return null;
      }
      i++;
    }
    int after = skipSpace(source, i);
    boolean titled = false;
    if (after > i && after < source.length() && "\"'(".indexOf(source.charAt(after)) >= 0) {
      char quote = source.charAt(after) == '(' ? ')' : source.charAt(after);
      // Bounded, so that many unclosed titles cannot each search the whole input.
      int end = after + 1;
      while (end < source.length() && source.charAt(end) != quote && end - after < MAX_TITLE) {
        end++;
      }
      if (end == source.length() || source.charAt(end) != quote) {
        return null;
      }
      after = skipSpace(source, end + 1);
      titled = true;
    }
    return after < source.length() && source.charAt(after) == ')'
        ? new Destination(after + 1, url.toString(), titled)
        : null;
  }

  private static int skipSpace(String source, int from) {
    int i = from;
    while (i < source.length() && " \t\n".indexOf(source.charAt(i)) >= 0) {
      i++;
    }
    return i;
  }

  private void entity() {
    var match = ENTITY.matcher(source).region(position, source.length());
    if (match.lookingAt()) {
      pending.append(decode(match));
      position = match.end();
    } else {
      pending.append('&');
      position++;
    }
  }

  private static String decode(Matcher entity) {
    String name = entity.group(1);
    if (name.charAt(0) != '#') {
      return NAMED.get(name);
    }
    boolean hex = name.charAt(1) == 'x' || name.charAt(1) == 'X';
    int value = Integer.parseInt(name.substring(hex ? 2 : 1), hex ? 16 : 10);
    boolean usable =
        value > 0 && Character.isValidCodePoint(value) && (value < 0xd800 || value > 0xdfff);
    return usable ? Character.toString(value) : entity.group();
  }

  private void run(char marker) {
    int length = runLength(position, marker);
    char before = position == 0 ? 0 : source.charAt(position - 1);
    char after = position + length >= source.length() ? 0 : source.charAt(position + length);
    position += length;
    boolean opens = leftFlanking(before, after);
    boolean closes = rightFlanking(before, after);
    if (marker == '_') {
      boolean left = opens;
      opens = left && (!closes || punctuation(before));
      closes = closes && (!left || punctuation(after));
    } else if (marker == '~' && length != 2) {
      opens = false;
      closes = false;
    }
    if (!opens && !closes) {
      for (int i = 0; i < length; i++) {
        pending.append(marker);
      }
      return;
    }
    flush();
    var run = new Run();
    run.marker = marker;
    run.length = length;
    run.original = length;
    run.opens = opens;
    run.closes = closes;
    run.item = append(new Item());
    run.item.run = run;
    run.previous = runsTail;
    runsTail.next = run;
    runsTail = run;
  }

  /** CommonMark's "process emphasis" over the markers that follow {@code bottom}. */
  private void emphasise(Run bottom) {
    var floors = new HashMap<String, Run>();
    Run closer = bottom.next;
    while (closer != null) {
      if (!closer.closes) {
        closer = closer.next;
        continue;
      }
      String kind = "" + closer.marker + closer.opens + closer.original % 3;
      Run floor = floors.getOrDefault(kind, bottom);
      Run opener = closer.previous;
      while (opener != bottom && opener != floor && !pairs(opener, closer)) {
        opener = opener.previous;
      }
      if (opener == bottom || opener == floor) {
        floors.put(kind, closer.previous);
        if (!closer.opens) {
          unlink(closer);
        }
        closer = closer.next;
        continue;
      }
      int used = closer.marker == '~' || (opener.length >= 2 && closer.length >= 2) ? 2 : 1;
      Tag tag = closer.marker == '~' ? Tag.STRIKE : used == 2 ? Tag.STRONG : Tag.EM;
      enclose(opener.item, closer.item, tag, null);
      // Markers between the pair can no longer match anything.
      opener.next = closer;
      closer.previous = opener;
      opener.length -= used;
      closer.length -= used;
      if (opener.length == 0) {
        remove(opener.item);
        unlink(opener);
      }
      if (closer.length == 0) {
        remove(closer.item);
        unlink(closer);
        closer = closer.next;
      }
    }
    bottom.next = null;
    runsTail = bottom;
  }

  private static boolean pairs(Run opener, Run closer) {
    if (opener.marker != closer.marker || !opener.opens) {
      return false;
    }
    if (closer.marker == '~') {
      return true;
    }
    return !(opener.closes || closer.opens)
        || (opener.original + closer.original) % 3 != 0
        || (opener.original % 3 == 0 && closer.original % 3 == 0);
  }

  private void unlink(Run run) {
    run.previous.next = run.next;
    if (run.next == null) {
      runsTail = run.previous;
    } else {
      run.next.previous = run.previous;
    }
  }

  private void push(String tag, String literal, boolean image) {
    flush();
    var opener = new Opener();
    opener.tag = tag;
    opener.image = image;
    opener.runsBefore = runsTail;
    opener.item = append(new Item());
    opener.item.text = literal;
    opener.order = ++opened;
    if (tag == null) {
      brackets.add(opener);
    } else {
      tags.add(opener);
      openTags.merge(tag, 1, Integer::sum);
    }
  }

  private Opener popTag() {
    Opener opener = tags.removeLast();
    openTags.merge(opener.tag, -1, Integer::sum);
    return opener;
  }

  /** Forgets everything opened after this point: it stays as the characters that were written. */
  private void dropAfter(int order) {
    while (!tags.isEmpty() && tags.getLast().order > order) {
      popTag();
    }
    while (!brackets.isEmpty() && brackets.getLast().order > order) {
      brackets.removeLast();
    }
  }

  private void wrap(Opener opener, Tag tag, String href) {
    emphasise(opener.runsBefore);
    var end = append(new Item());
    end.text = "";
    enclose(opener.item, end, tag, href);
    remove(opener.item);
    remove(end);
  }

  /** Replaces everything strictly between two items with one element. */
  private void enclose(Item from, Item to, Tag tag, String href) {
    var inside = collect(from, to);
    var item = new Item();
    item.depth = inside.depth + 1;
    if (item.depth > MAX_DEPTH) {
      throw refusal("Formatting is nested too deeply.");
    }
    item.element = new Element(tag, href, inside.nodes);
    item.previous = from;
    item.next = to;
    from.next = item;
    to.previous = item;
  }

  private record Content(List<Node> nodes, int depth) {}

  private Content collect(Item from, Item to) {
    var nodes = new ArrayList<Node>();
    var text = new StringBuilder();
    int depth = 0;
    for (Item item = from.next; item != to; item = item.next) {
      if (item.element != null) {
        if (!text.isEmpty()) {
          nodes.add(new Text(text.toString()));
          text.setLength(0);
        }
        nodes.add(item.element);
        depth = Math.max(depth, item.depth);
      } else if (item.run != null) {
        for (int i = 0; i < item.run.length; i++) {
          text.append(item.run.marker);
        }
      } else {
        text.append(item.text);
      }
    }
    if (!text.isEmpty()) {
      nodes.add(new Text(text.toString()));
    }
    return new Content(nodes, depth);
  }

  private void element(Tag tag, String href, List<Node> children, int depth) {
    flush();
    var item = append(new Item());
    item.element = new Element(tag, href, new ArrayList<>(children));
    item.depth = depth;
  }

  private void flush() {
    if (!pending.isEmpty()) {
      append(new Item()).text = pending.toString();
      pending.setLength(0);
    }
  }

  private Item append(Item item) {
    item.previous = tail;
    tail.next = item;
    tail = item;
    return item;
  }

  private void remove(Item item) {
    item.previous.next = item.next;
    if (item.next == null) {
      tail = item.previous;
    } else {
      item.next.previous = item.previous;
    }
  }

  private int runLength(int from, char c) {
    int end = from;
    while (end < source.length() && source.charAt(end) == c) {
      end++;
    }
    return end - from;
  }

  private static boolean isAsciiPunctuation(char c) {
    return c > ' ' && c < 127 && !Character.isLetterOrDigit(c);
  }

  private static McpToolFailure refusal(String message) {
    return new McpToolFailure("VALIDATION_FAILED", message);
  }
}
