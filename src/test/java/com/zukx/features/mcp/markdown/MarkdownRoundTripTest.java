package com.zukx.features.mcp.markdown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zukx.features.mcp.McpToolFailure;
import com.zukx.features.mcp.markdown.RichText.Element;
import com.zukx.features.mcp.markdown.RichText.Node;
import com.zukx.features.mcp.markdown.RichText.Tag;
import com.zukx.features.mcp.markdown.RichText.Text;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Exporting a block and reading the Markdown back must give the same stored values, for every shape
 * the editor writes.
 */
class MarkdownRoundTripTest {
  record Fixture(String text, String richText) {}

  static List<Fixture> editorBlocks() {
    return List.of(
        new Fixture("", null),
        new Fixture("Plain words, with \"quotes\" & <angles>.", null),
        new Fixture("# not a heading\n- not a list\n1. nor this\n> nor this\n---", null),
        new Fixture("a*b_c`d[e]f~g\\h|i !j &amp; &nosuch;", null),
        new Fixture(
            "a bold em under struck code",
            """
            a <strong>bold</strong> <em>em</em> <u>under</u> <s>struck</s> <code>code</code>"""),
        new Fixture(
            "small and large", "<small>small</small> and <span data-size=\"large\">large</span>"),
        new Fixture(
            "see the docs here",
            "see <a href=\"https://example.com/docs?a=1&amp;b=2\">the docs</a> here"),
        new Fixture("wiki", "<a href=\"https://en.wikipedia.org/wiki/A_(b)\">wiki</a>"),
        new Fixture(
            "bold italic linked",
            "<strong><em><a href=\"https://a.io/\">bold italic linked</a></em></strong>"),
        new Fixture("abc", "<em>a<strong>b</strong>c</em>"),
        new Fixture("ab", "<strong>a</strong><em>b</em>"),
        new Fixture("un believ able", "un <strong>believ</strong> able"),
        new Fixture("unbelievable", "un<em>believ</em>able"),
        new Fixture("say(hi)now", "say<em>(hi)</em>now"),
        new Fixture("x\"q\"y", "x<strong>&quot;q&quot;</strong>y"),
        new Fixture("two\nlines of bold", "two\n<strong>lines of bold</strong>"),
        new Fixture("a`b*c<d>", "<code>a`b*c&lt;d&gt;</code>"),
        new Fixture(
            "é \u2014 \ud83d\ude00\u00a0z", "é \u2014 <strong>\ud83d\ude00</strong>\u00a0z"),
        new Fixture("Wow!link", "Wow!<a href=\"http://a.io/\">link</a>"),
        new Fixture("<script>alert(1)</script>", "<em>&lt;script&gt;alert(1)&lt;/script&gt;</em>"));
  }

  @ParameterizedTest
  @MethodSource("editorBlocks")
  void givesBackExactlyWhatTheEditorStored(Fixture fixture) {
    String markdown = RichTextMarkdown.fromBlock(fixture.text(), fixture.richText());
    var content = RichTextMarkdown.toBlock(markdown);
    assertEquals(fixture.text(), content.text(), markdown);
    assertEquals(fixture.richText(), content.richText(), markdown);
  }

  @ParameterizedTest
  @CsvSource({
    "a <b>b</b> <i>i</i>, a b i, a <strong>b</strong> <em>i</em>",
    "<strong>x</strong><strong>y</strong>, xy, <strong>xy</strong>",
    "<strong>bold </strong>rest, bold rest, <strong>bold</strong> rest",
    "one<br>two, 'one\ntwo',"
  })
  void readsOtherStoredShapesAsTheSameAppearance(String stored, String text, String expected) {
    var content = RichTextMarkdown.toBlock(RichTextMarkdown.fromBlock(text, stored));
    assertEquals(text, content.text());
    assertEquals(expected, content.richText());
  }

  private static final String[] PIECES = {
    "a",
    "b",
    "word",
    " ",
    " ",
    "  ",
    "\n",
    "1",
    "12",
    ".",
    ")",
    "(",
    "*",
    "**",
    "_",
    "__",
    "~",
    "~~",
    "`",
    "``",
    "[",
    "]",
    "<",
    ">",
    "\\",
    "&",
    "&amp;",
    "&#65;",
    ";",
    "#",
    "-",
    "+",
    "=",
    "|",
    "!",
    ":",
    "\"",
    "'",
    "é",
    "\u2014",
    "\u00a0",
    "\ud83d\ude00",
    "<u>",
    "</u>",
    "<br>",
    "https://a.io",
    "](",
    "![",
    "x"
  };

  private static final String[] LINKS = {
    "https://a.io/",
    "http://a.io/p?x=1&y=2",
    "https://a.io/?q=&amp;x",
    "https://en.wikipedia.org/wiki/A_(b)",
    "https://a.io/a)b",
    "https://a.io/%20*_~[x]?q=`[x]`",
    "https://a.io/?p=a\\b&q=)("
  };

  @Test
  void usesLinksABrowserWouldStore() {
    for (String link : LINKS) {
      assertEquals(link, Links.normalize(link));
    }
  }

  @Test
  void survivesRandomEditorContent() {
    var random = new Random(20261222);
    for (int run = 0; run < 40_000; run++) {
      var tree = RichText.normalize(RichText.normalize(nodes(random, 0, false)));
      String text = RichText.plainText(tree);
      String richText = RichText.write(tree);
      String expected = richText.equals(RichText.escapeText(text)) ? null : richText;
      String markdown = RichTextMarkdown.fromBlock(text, expected);
      String context = "run " + run + " richText=" + richText + " markdown=" + markdown;
      var content = assertReads(markdown, context);
      assertEquals(text, content.text(), context);
      assertEquals(expected, content.richText(), context);
    }
  }

  /** A block's own Markdown behind its block marker is read back as that one block. */
  @Test
  void readsABlockBackFromItsOwnLines() {
    var random = new Random(99);
    String[][] kinds = {
      {"text", ""},
      {"heading", "# "},
      {"subheading", "## "},
      {"bulleted-list", "- "},
      {"numbered-list", "1. "},
      {"block-quote", "> "}
    };
    int checked = 0;
    for (int run = 0; run < 60_000; run++) {
      String[] kind = kinds[random.nextInt(kinds.length)];
      var tree = RichText.normalize(RichText.normalize(nodes(random, 0, false)));
      String text = RichText.plainText(tree);
      String markup = RichText.write(tree);
      String richText = markup.equals(RichText.escapeText(text)) ? null : markup;
      if (!fitsOneBlock(kind[0], text)) {
        continue;
      }
      String markdown = RichTextMarkdown.fromBlock(text, richText);
      String written =
          kind[0].equals("block-quote")
              ? "> " + markdown.replace("\n", "\n> ")
              : kind[1] + markdown;
      String context = "run " + run + " " + kind[0] + " written=" + written;
      List<ObjectNode> blocks;
      try {
        blocks = BlockMarkdown.parse(written);
      } catch (McpToolFailure refused) {
        // "- [ ] x" and "- - x" look like constructs a list item cannot hold.
        assertTrue(kind[0].endsWith("-list"), context + " " + refused.getMessage());
        continue;
      }
      checked++;
      assertEquals(1, blocks.size(), context);
      assertEquals(kind[0], blocks.get(0).path("type").asText(), context);
      assertEquals(text, blocks.get(0).path("text").asText(), context);
      assertEquals(richText, blocks.get(0).path("richText").textValue(), context);
    }
    assertTrue(checked > 5_000, "checked " + checked);
  }

  /** A blank line ends a block, and headings and list items are one trimmed line. */
  private static boolean fitsOneBlock(String type, String text) {
    boolean noBlankLine = text.lines().noneMatch(String::isBlank) && !text.endsWith("\n");
    return switch (type) {
      case "text" -> noBlankLine;
      case "block-quote" -> noBlankLine;
      default ->
          !text.isBlank()
              && text.indexOf('\n') < 0
              && text.equals(text.strip())
              && !(type.endsWith("heading") && text.endsWith("#"));
    };
  }

  @Test
  void isStableForRandomMarkdown() {
    var random = new Random(7);
    int accepted = 0;
    for (int run = 0; run < 40_000; run++) {
      var markdown = new StringBuilder();
      for (int i = random.nextInt(14); i >= 0; i--) {
        markdown.append(PIECES[random.nextInt(PIECES.length)]);
      }
      RichTextMarkdown.Content first;
      try {
        first = RichTextMarkdown.toBlock(markdown.toString());
      } catch (McpToolFailure refused) {
        continue;
      }
      accepted++;
      String exported = RichTextMarkdown.fromBlock(first.text(), first.richText());
      String context = "run " + run + " markdown=" + markdown + " exported=" + exported;
      var second = assertReads(exported, context);
      assertEquals(first.text(), second.text(), context);
      assertEquals(first.richText(), second.richText(), context);
    }
    assertTrue(accepted > 30_000, "accepted " + accepted);
  }

  private static RichTextMarkdown.Content assertReads(String markdown, String context) {
    try {
      return RichTextMarkdown.toBlock(markdown);
    } catch (McpToolFailure refused) {
      throw new AssertionError(context + " was refused: " + refused.getMessage(), refused);
    }
  }

  private static List<Node> nodes(Random random, int depth, boolean inLink) {
    var nodes = new ArrayList<Node>();
    for (int i = random.nextInt(depth == 0 ? 6 : 3); i >= 0; i--) {
      if (depth < 3 && random.nextInt(3) == 0) {
        Tag tag = Tag.values()[random.nextInt(Tag.values().length)];
        if (tag == Tag.LINK && inLink) {
          tag = Tag.STRONG;
        }
        String href = tag == Tag.LINK ? LINKS[random.nextInt(LINKS.length)] : null;
        nodes.add(new Element(tag, href, nodes(random, depth + 1, inLink || tag == Tag.LINK)));
      } else {
        var text = new StringBuilder();
        for (int j = random.nextInt(4); j >= 0; j--) {
          text.append(PIECES[random.nextInt(PIECES.length)]);
        }
        nodes.add(new Text(text.toString()));
      }
    }
    return nodes;
  }
}
