package com.zukx.features.mcp.markdown;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class RichTextMarkdownTest {
  private static void converts(String text, String richText, String markdown) {
    assertEquals(markdown, RichTextMarkdown.fromBlock(text, richText), richText);
  }

  @Test
  void keepsPlainTextAsItIs() {
    converts("It's 5:30 - a fine day (really).", null, "It's 5:30 - a fine day (really).");
    converts("", null, "");
    converts("two\nlines", null, "two\nlines");
  }

  @Test
  void convertsEveryAllowedTag() {
    converts("a bold b", "a <strong>bold</strong> b", "a **bold** b");
    converts("a bold b", "a <b>bold</b> b", "a **bold** b");
    converts("an em here", "an <em>em</em> here", "an *em* here");
    converts("an em here", "an <i>em</i> here", "an *em* here");
    converts("so gone now", "so <s>gone</s> now", "so ~~gone~~ now");
    converts("run x = 1 now", "run <code>x = 1</code> now", "run `x = 1` now");
    converts("an under line", "an <u>under</u> line", "an <u>under</u> line");
    converts("fine print", "<small>fine</small> print", "<small>fine</small> print");
    converts(
        "big words",
        "<span data-size=\"large\">big</span> words",
        "<span data-size=\"large\">big</span> words");
    converts(
        "see docs now",
        "see <a href=\"https://example.com/docs\">docs</a> now",
        "see [docs](https://example.com/docs) now");
    converts("one\ntwo", "one<br>two", "one\ntwo");
    converts("one\ntwo", "one<br/>two", "one\ntwo");
    converts("one\ntwo", "<strong>one</strong>\r\ntwo", "**one**\ntwo");
  }

  @Test
  void convertsNestedFormatting() {
    converts("x", "<strong><em>x</em></strong>", "**_x_**");
    converts("x", "<em><strong>x</strong></em>", "*__x__*");
    converts("a b", "<strong>a <em>b</em></strong>", "**a _b_**");
    converts("a b c", "<em>a <strong>b</strong> c</em>", "*a **b** c*");
    converts("ab", "<em>a<strong>b</strong></em>", "*a<strong>b</strong>*");
    converts(
        "bold link",
        "<a href=\"https://a.io\"><strong>bold link</strong></a>",
        "[**bold link**](https://a.io)");
    converts(
        "go here now",
        "<strong>go <a href=\"https://a.io\">here</a> now</strong>",
        "**go [here](https://a.io) now**");
    converts("call f()", "<strong>call <code>f()</code></strong>", "**call `f()`**");
    converts("x y", "<u><s>x</s> y</u>", "<u>~~x~~ y</u>");
    converts("x", "<code><strong>x</strong></code>", "<code>**x**</code>");
  }

  @Test
  void mergesNeighboursDropsEmptiesAndMovesEdgeSpacesOutOfMarkers() {
    converts("ab", "<strong>a</strong><strong>b</strong>", "**ab**");
    converts("ab", "<strong>a</strong><em></em><b>b</b>", "**ab**");
    converts("ab", "<strong><strong>a</strong>b</strong>", "**ab**");
    converts("bold rest", "<strong>bold </strong>rest", "**bold** rest");
    converts("a bold", "a<em> bold</em>", "a *bold*");
    converts("a b", "a<strong> </strong>b", "a b");
    converts("x", "<em></em>x<s></s><code></code>", "x");
  }

  @Test
  void usesAnUnambiguousFormWhenMarkersWouldNotParse() {
    converts("x\"q\"y", "x<strong>&quot;q&quot;</strong>y", "x<strong>\"q\"</strong>y");
    converts("say(hi)now", "say<em>(hi)</em>now", "say<em>(hi)</em>now");
    converts("unbelievable", "un<strong>believ</strong>able", "un**believ**able");
    converts("ab", "<strong>a</strong><em>b</em>", "__a__*b*");
    converts("abc", "a<strong>b</strong><em>c</em>", "a<strong>b</strong>*c*");
    converts("ab", "<s>a</s><u>b</u>", "~~a~~<u>b</u>");
  }

  @Test
  void convertsLinksSafely() {
    converts(
        "w",
        "<a href=\"https://en.wikipedia.org/wiki/A_(b)\">w</a>",
        "[w](<https://en.wikipedia.org/wiki/A_(b)>)");
    converts("q", "<a href=\"https://a.io/?x=1&amp;y=2\">q</a>", "[q](https://a.io/?x=1&y=2)");
    converts(
        "q", "<a href=\"https://a.io/?x=1&amp;amp;y\">q</a>", "[q](https://a.io/?x=1\\&amp;y)");
    converts("s", "<a href=\"https://a.io/a b\">s</a>", "[s](https://a.io/a%20b)");
    converts("Wow!link", "Wow!<a href=\"http://a.io\">link</a>", "Wow\\![link](http://a.io)");
    converts(
        "ab",
        "<a href=\"https://a.io\">a</a><a href=\"https://b.io\">b</a>",
        "[a](https://a.io)[b](https://b.io)");
    converts(
        "ab",
        "<a href=\"https://a.io\">a<a href=\"https://b.io\">b</a></a>",
        "[a](https://a.io)[b](https://b.io)");
  }

  @ParameterizedTest
  @CsvSource({
    "javascript:alert(1)",
    "data:text/html;base64,AAAA",
    "/relative",
    "mailto:a@b.io",
    "https://user:secret@a.io/",
    "https://",
    "''"
  })
  void dropsLinksTheReaderWouldNotRenderButKeepsTheirWords(String href) {
    converts("words", "<a href=\"" + href + "\">words</a>", "words");
  }

  @Test
  void unwrapsAnythingOutsideTheAllowlist() {
    converts("a b c", "<div>a <font color=\"red\">b</font></div> <p>c</p>", "a b c");
    converts("ab", "<span style=\"color:red\">a</span><!-- note -->b", "ab");
    converts("bold", "<strong onclick=\"x()\" data-y='<em>'>bold</strong>", "**bold**");
    converts(
        "big still big",
        "<span data-size=\"large\">big <span class=\"x\">still</span> big</span>",
        "<span data-size=\"large\">big still big</span>");
    converts("ab", "a<script>alert(1)</script><style>p{}</style>b", "ab");
  }

  @Test
  void toleratesUnbalancedMarkup() {
    converts("bold", "<strong>bold", "**bold**");
    converts("ab", "a</em>b", "ab");
    converts("a < b", "a < b", "a \\< b");
    converts("x <y", "x <y", "x \\<y");
  }

  @Test
  void decodesEntities() {
    converts("a & b", "a &amp; b", "a & b");
    converts("<tag>", "&lt;tag&gt;", "\\<tag\\>");
    converts("\"q\" 'a' 'b'", "&quot;q&quot; &#39;a&#39; &#x27;b&apos;", "\"q\" 'a' 'b'");
    converts("a\u00a0b", "a&nbsp;b", "a\u00a0b");
    converts("&unknown; &", "&unknown; &", "\\&unknown; &");
    converts("&amp;", "&amp;amp;", "\\&amp;");
  }

  @Test
  void escapesEverythingMarkdownWouldReadAsFormatting() {
    converts("a*b_c`d[e]f~g\\h<i>", null, "a\\*b\\_c\\`d\\[e\\]f\\~g\\\\h\\<i\\>");
    converts("# not a heading", null, "\\# not a heading");
    converts("## nor this", null, "\\## nor this");
    converts("#hashtag", null, "#hashtag");
    converts("- not a list", null, "\\- not a list");
    converts("+ nor this", null, "\\+ nor this");
    converts("---", null, "\\---");
    converts("-5 degrees", null, "-5 degrees");
    converts("title\n===", null, "title\n\\===");
    converts("1. not numbered", null, "1\\. not numbered");
    converts("2) nor this", null, "2\\) nor this");
    converts("1.5 litres", null, "1.5 litres");
    converts("> not a quote", null, "\\> not a quote");
    converts("a | b\n|---|---|", null, "a | b\n\\|---|---|");
    converts("a\n:--", null, "a\n\\:--");
    converts("![x](y)", null, "!\\[x\\](y)");
    converts("  - indented", null, "  \\- indented");
  }

  @Test
  void escapesAtTheStartOfALineAfterABreakToo() {
    converts("a\n# b", "a<br># b", "a\n\\# b");
    converts("# b", "<strong># b</strong>", "**# b**");
  }

  @Test
  void leavesCodeUnescapedAndFencesBackticks() {
    converts("a*b_c<d>", "<code>a*b_c&lt;d&gt;</code>", "`a*b_c<d>`");
    converts("a`b", "<code>a`b</code>", "``a`b``");
    converts("`x`", "<code>`x`</code>", "`` `x` ``");
    converts(" x ", "<code> x </code>", "`  x  `");
    converts("a\nb", "<code>a\nb</code>", "<code>a\nb</code>");
    converts("`y", "`<code>y</code>", "\\``y`");
  }

  @Test
  void neverWritesALineThatReadsAsAReferenceDefinition() {
    converts(
        "a]:b",
        "<a href=\"https://a.io\"><code>a]:b</code></a>",
        "[<code>a\\]:b</code>](https://a.io)");
  }

  @Test
  void prefersTheTextWhenTheMarkupNoLongerMatchesIt() {
    // The editor treats the plain text as the truth and drops formatting that disagrees with it.
    converts("new words", "<strong>old words</strong>", "new words");
    converts("2*2", "<em>stale</em>", "2\\*2");
  }
}
