package com.zukx.features.mcp.markdown;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Reads a block's {@code richText} into a small tree, keeping only what the frontend sanitizer
 * ({@code features/canvas/clipboard.ts}) keeps: the same tags, the same attributes and the same
 * kind of link targets. A {@code <br>} is a newline.
 */
final class RichText {
  sealed interface Node {}

  record Text(String value) implements Node {}

  /** {@code href} is set for links only; {@code tag} is one of the {@link Tag} values. */
  record Element(Tag tag, String href, List<Node> children) implements Node {}

  enum Tag {
    STRONG("strong"),
    EM("em"),
    UNDERLINE("u"),
    STRIKE("s"),
    CODE("code"),
    LINK("a"),
    SMALL("small"),
    LARGE("span");

    final String html;

    Tag(String html) {
      this.html = html;
    }
  }

  private static final Map<String, Tag> TAGS =
      Map.of(
          "strong", Tag.STRONG,
          "b", Tag.STRONG,
          "em", Tag.EM,
          "i", Tag.EM,
          "u", Tag.UNDERLINE,
          "s", Tag.STRIKE,
          "code", Tag.CODE,
          "a", Tag.LINK,
          "small", Tag.SMALL,
          "span", Tag.LARGE);
  private static final Set<String> SKIPPED =
      Set.of("script", "style", "iframe", "object", "embed", "template");
  private static final Pattern ATTRIBUTE =
      Pattern.compile("([^\\s=/>]+)(?:\\s*=\\s*(?:\"([^\"]*)\"?|'([^']*)'?|([^\\s>]+)))?");
  private static final Pattern ENTITY =
      Pattern.compile("&(amp|lt|gt|quot|apos|nbsp|#\\d{1,7}|#[xX][0-9a-fA-F]{1,6});");

  private RichText() {}

  static List<Node> parse(String markup) {
    return new Parser(markup).parse();
  }

  /** The markup the editor stores for this tree; a line break stays a newline. */
  static String write(List<Node> nodes) {
    var markup = new StringBuilder();
    write(nodes, markup);
    return markup.toString();
  }

  private static void write(List<Node> nodes, StringBuilder markup) {
    for (Node node : nodes) {
      if (node instanceof Text leaf) {
        markup.append(escapeText(leaf.value()));
        continue;
      }
      var element = (Element) node;
      markup.append('<').append(element.tag().html);
      if (element.tag() == Tag.LINK) {
        markup.append(" href=\"").append(escapeText(element.href())).append('"');
      } else if (element.tag() == Tag.LARGE) {
        markup.append(" data-size=\"large\"");
      }
      markup.append('>');
      write(element.children(), markup);
      markup.append("</").append(element.tag().html).append('>');
    }
  }

  /** The frontend's {@code escapeText}. */
  static String escapeText(String value) {
    return value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;");
  }

  static String plainText(List<Node> nodes) {
    var text = new StringBuilder();
    append(nodes, text);
    return text.toString();
  }

  private static void append(List<Node> nodes, StringBuilder text) {
    for (Node node : nodes) {
      if (node instanceof Text leaf) {
        text.append(leaf.value());
      } else {
        append(((Element) node).children(), text);
      }
    }
  }

  private static String decode(String value) {
    return ENTITY
        .matcher(value)
        .replaceAll(
            match -> {
              String name = match.group(1);
              String decoded =
                  switch (name) {
                    case "amp" -> "&";
                    case "lt" -> "<";
                    case "gt" -> ">";
                    case "quot" -> "\"";
                    case "apos" -> "'";
                    case "nbsp" -> "\u00a0";
                    default -> codePoint(name, match.group());
                  };
              return java.util.regex.Matcher.quoteReplacement(decoded);
            });
  }

  private static String codePoint(String name, String raw) {
    boolean hex = name.charAt(1) == 'x' || name.charAt(1) == 'X';
    int value = Integer.parseInt(name.substring(hex ? 2 : 1), hex ? 16 : 10);
    return value > 0 && Character.isValidCodePoint(value) ? Character.toString(value) : raw;
  }

  /** An absolute http or https address without credentials, or null. */
  private static String safeLink(String href) {
    String url = href.strip().replaceAll("[\\t\\r\\n]", "");
    String lower = url.toLowerCase(Locale.ROOT);
    int start = lower.startsWith("https://") ? 8 : lower.startsWith("http://") ? 7 : 0;
    if (start == 0) {
      return null;
    }
    int end = start;
    while (end < url.length() && "/?#\\".indexOf(url.charAt(end)) < 0) {
      end++;
    }
    String authority = url.substring(start, end);
    if (authority.isEmpty() || authority.contains("@") || authority.contains(" ")) {
      return null;
    }
    return url.replace(" ", "%20").replace("<", "%3C").replace(">", "%3E");
  }

  private static final class Parser {
    /** Far beyond real formatting; it bounds every walk of the open elements and the tree. */
    private static final int MAX_DEPTH = 64;

    /** An open element; a null {@code element} only absorbs its own closing tag. */
    private record Open(String name, Element element) {}

    private final String markup;
    private final List<Node> root = new ArrayList<>();
    private final List<Open> open = new ArrayList<>();
    private int position;
    private int[] tagEnds;

    private Parser(String markup) {
      this.markup = markup;
    }

    private List<Node> parse() {
      while (position < markup.length()) {
        int start = markup.indexOf('<', position);
        if (start < 0) {
          text(markup.substring(position));
          break;
        }
        text(markup.substring(position, start));
        tag(start);
      }
      return root;
    }

    private void tag(int start) {
      if (markup.startsWith("<!--", start)) {
        int end = markup.indexOf("-->", start + 4);
        position = end < 0 ? markup.length() : end + 3;
        return;
      }
      boolean closing = markup.startsWith("</", start);
      int nameStart = start + (closing ? 2 : 1);
      int end = nameStart;
      while (end < markup.length() && isNameCharacter(markup.charAt(end))) {
        end++;
      }
      int close = end == nameStart || !isLetter(markup.charAt(nameStart)) ? -1 : closeOfTag(end);
      if (close < 0) {
        text("<");
        position = start + 1;
        return;
      }
      String name = markup.substring(nameStart, end).toLowerCase(Locale.ROOT);
      position = close + 1;
      if (closing) {
        close(name);
      } else {
        open(name, markup.substring(end, close));
      }
    }

    /** The first {@code >} outside quotes at or after {@code from}, or -1. */
    private int closeOfTag(int from) {
      if (tagEnds == null) {
        tagEnds = tagEnds();
      }
      return tagEnds[from];
    }

    /** {@link #closeOfTag} for every position at once: scanning per tag would be quadratic. */
    private int[] tagEnds() {
      int length = markup.length();
      int[] ends = new int[length + 1];
      ends[length] = -1;
      int nextDouble = -1;
      int nextSingle = -1;
      for (int i = length - 1; i >= 0; i--) {
        char c = markup.charAt(i);
        if (c == '>') {
          ends[i] = i;
        } else if (c == '"') {
          ends[i] = nextDouble < 0 ? -1 : ends[nextDouble + 1];
          nextDouble = i;
        } else if (c == '\'') {
          ends[i] = nextSingle < 0 ? -1 : ends[nextSingle + 1];
          nextSingle = i;
        } else {
          ends[i] = ends[i + 1];
        }
      }
      return ends;
    }

    private void open(String name, String attributes) {
      if (SKIPPED.contains(name)) {
        skip(name);
        return;
      }
      if (name.equals("br")) {
        text("\n");
        return;
      }
      Tag tag = TAGS.get(name);
      if (tag == null || open.size() >= MAX_DEPTH) {
        return;
      }
      String href = null;
      if (tag == Tag.LINK) {
        close("a");
        String raw = attribute(attributes, "href");
        href = raw == null ? null : safeLink(decode(raw));
      }
      boolean kept =
          (tag != Tag.LINK || href != null)
              && (tag != Tag.LARGE || "large".equalsIgnoreCase(attribute(attributes, "data-size")));
      var element = kept ? new Element(tag, href, new ArrayList<>()) : null;
      if (element != null) {
        children().add(element);
      }
      open.add(new Open(tag.html, element));
    }

    /** Closes the nearest open element of this name and everything opened inside it. */
    private void close(String name) {
      Tag tag = TAGS.get(name);
      if (tag == null) {
        return;
      }
      for (int i = open.size() - 1; i >= 0; i--) {
        if (open.get(i).name().equals(tag.html)) {
          open.subList(i, open.size()).clear();
          return;
        }
      }
    }

    private void skip(String name) {
      var end = Pattern.compile("</" + name + "\\s*>", Pattern.CASE_INSENSITIVE).matcher(markup);
      position = end.find(position) ? end.end() : markup.length();
    }

    private List<Node> children() {
      for (int i = open.size() - 1; i >= 0; i--) {
        if (open.get(i).element() != null) {
          return open.get(i).element().children();
        }
      }
      return root;
    }

    private void text(String raw) {
      if (!raw.isEmpty()) {
        children().add(new Text(decode(raw)));
      }
    }

    private static String attribute(String attributes, String name) {
      var match = ATTRIBUTE.matcher(attributes);
      while (match.find()) {
        if (match.group(1).equalsIgnoreCase(name)) {
          for (int group = 2; group <= 4; group++) {
            if (match.group(group) != null) {
              return match.group(group);
            }
          }
          return "";
        }
      }
      return null;
    }

    private static boolean isLetter(char c) {
      return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static boolean isNameCharacter(char c) {
      return isLetter(c) || (c >= '0' && c <= '9') || c == '-';
    }
  }

  /**
   * One shape for each appearance: no element inside itself, no empty elements, equal neighbours
   * merged, and no space just inside bold, italic or strikethrough (Markdown markers cannot enclose
   * it).
   */
  static List<Node> normalize(List<Node> nodes) {
    return mergeText(hoistSpaces(mergeElements(prune(nodes, new HashMap<>()))));
  }

  private static List<Node> prune(List<Node> nodes, Map<Tag, Boolean> around) {
    var result = new ArrayList<Node>();
    for (Node node : nodes) {
      if (node instanceof Text text) {
        result.add(text);
        continue;
      }
      var element = (Element) node;
      if (around.containsKey(element.tag())) {
        result.addAll(prune(element.children(), around));
        continue;
      }
      var inside = new HashMap<>(around);
      inside.put(element.tag(), true);
      var children = prune(element.children(), inside);
      if (!plainText(children).isEmpty()) {
        result.add(new Element(element.tag(), element.href(), children));
      }
    }
    return result;
  }

  private static List<Node> mergeElements(List<Node> nodes) {
    var merged = new ArrayList<Node>();
    // The children of the last element once it has absorbed a neighbour: appended to, not copied.
    List<Node> joined = null;
    for (Node node : nodes) {
      if (node instanceof Element next
          && !merged.isEmpty()
          && merged.getLast() instanceof Element last
          && last.tag() == next.tag()
          // Two links to one place next to each other were still written as two links.
          && next.tag() != Tag.LINK) {
        if (joined == null) {
          joined = new ArrayList<>(last.children());
          merged.set(merged.size() - 1, new Element(last.tag(), last.href(), joined));
        }
        joined.addAll(next.children());
      } else {
        merged.add(node);
        joined = null;
      }
    }
    merged.replaceAll(
        node ->
            node instanceof Element element
                ? new Element(element.tag(), element.href(), mergeElements(element.children()))
                : node);
    return merged;
  }

  private static List<Node> hoistSpaces(List<Node> nodes) {
    var result = new ArrayList<Node>();
    for (Node node : nodes) {
      if (node instanceof Text) {
        result.add(node);
        continue;
      }
      var element = (Element) node;
      var children = new ArrayList<>(hoistSpaces(element.children()));
      if (element.tag() != Tag.STRONG && element.tag() != Tag.EM && element.tag() != Tag.STRIKE) {
        result.add(new Element(element.tag(), element.href(), children));
        continue;
      }
      children = new ArrayList<>(mergeText(children));
      String leading = "";
      String trailing = "";
      if (!children.isEmpty() && children.getFirst() instanceof Text first) {
        String value = first.value();
        String rest = value.stripLeading();
        leading = value.substring(0, value.length() - rest.length());
        children.set(0, new Text(rest));
      }
      if (!children.isEmpty() && children.getLast() instanceof Text last) {
        String value = last.value();
        String rest = value.stripTrailing();
        trailing = value.substring(rest.length());
        children.set(children.size() - 1, new Text(rest));
      }
      children.removeIf(child -> child instanceof Text text && text.value().isEmpty());
      result.add(new Text(leading));
      if (!children.isEmpty()) {
        result.add(new Element(element.tag(), element.href(), children));
      }
      result.add(new Text(trailing));
    }
    return result;
  }

  private static List<Node> mergeText(List<Node> nodes) {
    var result = new ArrayList<Node>();
    var run = new StringBuilder();
    for (Node node : nodes) {
      if (node instanceof Element element) {
        addText(result, run);
        result.add(new Element(element.tag(), element.href(), mergeText(element.children())));
      } else {
        run.append(((Text) node).value());
      }
    }
    addText(result, run);
    return result;
  }

  private static void addText(List<Node> nodes, StringBuilder run) {
    if (!run.isEmpty()) {
      nodes.add(new Text(run.toString()));
      run.setLength(0);
    }
  }
}
