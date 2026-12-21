package com.zukx.features.mcp.markdown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zukx.features.mcp.McpToolFailure;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Markdown an agent writes, turned into the text and richText the editor would store. */
class MarkdownInlineTest {
  private static void reads(String markdown, String text, String richText) {
    var content = RichTextMarkdown.toBlock(markdown);
    assertEquals(text, content.text(), markdown);
    assertEquals(richText, content.richText(), markdown);
  }

  private static void plain(String markdown, String text) {
    reads(markdown, text, null);
  }

  @Test
  void storesNoRichTextForPlainWords() {
    plain("", "");
    plain("It's 5:30 - 5 < 6 & \"fine\" (really).", "It's 5:30 - 5 < 6 & \"fine\" (really).");
  }

  @Test
  void buildsEveryAllowedTag() {
    reads("a **bold** b", "a bold b", "a <strong>bold</strong> b");
    reads("a __bold__ b", "a bold b", "a <strong>bold</strong> b");
    reads("an *em* here", "an em here", "an <em>em</em> here");
    reads("an _em_ here", "an em here", "an <em>em</em> here");
    reads("so ~~gone~~ now", "so gone now", "so <s>gone</s> now");
    reads("run `x = 1` now", "run x = 1 now", "run <code>x = 1</code> now");
    reads("``a`b``", "a`b", "<code>a`b</code>");
    reads("an <u>under</u> line", "an under line", "an <u>under</u> line");
    reads("<small>fine</small> print", "fine print", "<small>fine</small> print");
    reads(
        "<span data-size=\"large\">big</span> words",
        "big words",
        "<span data-size=\"large\">big</span> words");
    reads("<strong>s</strong><em>e</em>", "se", "<strong>s</strong><em>e</em>");
    reads("<s>s</s> <code>c</code>", "s c", "<s>s</s> <code>c</code>");
    reads(
        "see [docs](https://example.com/docs) now",
        "see docs now",
        "see <a href=\"https://example.com/docs\">docs</a> now");
    reads("<https://a.io/p>", "https://a.io/p", "<a href=\"https://a.io/p\">https://a.io/p</a>");
  }

  @Test
  void nestsFormattingTheWayItWasWritten() {
    reads("**_x_**", "x", "<strong><em>x</em></strong>");
    reads("*__x__*", "x", "<em><strong>x</strong></em>");
    reads("***x***", "x", "<em><strong>x</strong></em>");
    reads("**a _b_**", "a b", "<strong>a <em>b</em></strong>");
    reads("*a **b** c*", "a b c", "<em>a <strong>b</strong> c</em>");
    reads("[**b**](https://a.io/)", "b", "<a href=\"https://a.io/\"><strong>b</strong></a>");
    reads(
        "**go [here](https://a.io/) now**",
        "go here now",
        "<strong>go <a href=\"https://a.io/\">here</a> now</strong>");
    reads("<u>~~x~~ y</u>", "x y", "<u><s>x</s> y</u>");
    reads("<code>**x**</code>", "x", "<code><strong>x</strong></code>");
  }

  @Test
  void escapesTheTextAndTheLinkExactlyAsTheEditorDoes() {
    reads(
        "**\"a\" & <b>** 'c'",
        "\"a\" & <b> 'c'",
        "<strong>&quot;a&quot; &amp; &lt;b&gt;</strong> 'c'");
    reads(
        "[q](https://a.io/?x=1&y=\"2\")", "q", "<a href=\"https://a.io/?x=1&amp;y=%222%22\">q</a>");
  }

  @Test
  void writesLinksTheWayTheBrowserWouldReadThem() {
    reads("[x](HTTP://Example.COM)", "x", "<a href=\"http://example.com/\">x</a>");
    reads("[x](https://a.io:443/b)", "x", "<a href=\"https://a.io/b\">x</a>");
    reads("[x](http://a.io:8080?q)", "x", "<a href=\"http://a.io:8080/?q\">x</a>");
    reads("[x](<https://a.io/a b>)", "x", "<a href=\"https://a.io/a%20b\">x</a>");
    reads("[x](https://a.io/a/./b/../c)", "x", "<a href=\"https://a.io/a/c\">x</a>");
    reads("[x](https://a.io/é?é#é)", "x", "<a href=\"https://a.io/%C3%A9?%C3%A9#%C3%A9\">x</a>");
    reads("[x](https://bücher.example/)", "x", "<a href=\"https://xn--bcher-kva.example/\">x</a>");
    reads(
        "[w](https://en.wikipedia.org/wiki/A_(b))",
        "w",
        "<a href=\"https://en.wikipedia.org/wiki/A_(b)\">w</a>");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "[x](javascript:alert(1))",
        "[x](data:text/html;base64,AAAA)",
        "[x](/relative)",
        "[x](mailto:a@b.io)",
        "[x](https://user:secret@a.io/)",
        "[x](https://)",
        "[x]()",
        "[x](&#106;avascript:alert(1))"
      })
  void refusesLinksTheReaderWouldNotRender(String markdown) {
    var refusal = assertThrows(McpToolFailure.class, () -> RichTextMarkdown.toBlock(markdown));
    assertTrue(refusal.getMessage().contains("http"), refusal.getMessage());
  }

  @Test
  void refusesWhatRichTextCannotHold() {
    for (String markdown :
        new String[] {
          "[x](https://a.io \"title\")",
          "see ![a](asset:6f1c2a4e-9d2b-4f0a-8c36-1b2a3c4d5e6f) here",
          "![a](https://a.io/p.png)",
          "[a [b](https://b.io) c](https://a.io)",
          "a\u0000b"
        }) {
      assertThrows(McpToolFailure.class, () -> RichTextMarkdown.toBlock(markdown), markdown);
    }
  }

  @Test
  void keepsRawHtmlAsText() {
    plain("<script>alert(1)</script>", "<script>alert(1)</script>");
    plain("<img src=x onerror=alert(1)>", "<img src=x onerror=alert(1)>");
    plain("<a href=\"https://a.io\">x</a>", "<a href=\"https://a.io\">x</a>");
    plain("<div>a</div><!-- b -->", "<div>a</div><!-- b -->");
    plain("<strong onclick=\"x()\">a</strong>", "<strong onclick=\"x()\">a</strong>");
    plain("<span style=\"color:red\">a</span>", "<span style=\"color:red\">a</span>");
    plain("<u>unclosed and </s> unopened", "<u>unclosed and </s> unopened");
    reads(
        "**<script>x</script>**",
        "<script>x</script>",
        "<strong>&lt;script&gt;x&lt;/script&gt;</strong>");
  }

  @Test
  void leavesLoneMarkersAlone() {
    plain("snake_case_name", "snake_case_name");
    plain("2 * 3 * 4", "2 * 3 * 4");
    plain("**open", "**open");
    plain("~5 to ~10", "~5 to ~10");
    plain("`open", "`open");
    plain("[not a link]", "[not a link]");
    plain("[apart] (https://a.io)", "[apart] (https://a.io)");
    plain("\\*not\\* \\[a](https://a.io)", "*not* [a](https://a.io)");
    plain("C:\\path", "C:\\path");
  }

  @Test
  void keepsLinesAndSpacesAsTheyAre() {
    plain("one\ntwo", "one\ntwo");
    plain("one\r\ntwo\rthree", "one\ntwo\nthree");
    plain("  indented\n\nafter a gap  ", "  indented\n\nafter a gap  ");
    plain("hard\\\nbreak", "hard\nbreak");
    plain("a<br>b<br/>c", "a\nb\nc");
    reads("**a\nb**", "a\nb", "<strong>a\nb</strong>");
  }

  @Test
  void decodesEntities() {
    plain("&amp; &lt; &gt; &quot; &#65;&#x42; &copy;", "& < > \" AB \u00a9");
    plain("&nosuchthing; &", "&nosuchthing; &");
    plain("\\&amp;", "&amp;");
  }

  @Test
  void dropsFormattingAroundNothing() {
    var content = RichTextMarkdown.toBlock("<em></em>x<strong> </strong>");
    assertEquals("x ", content.text());
    assertNull(content.richText());
  }

  @Test
  void staysFastOnHostileInput() {
    String hostile =
        "[".repeat(20_000) + "*a_".repeat(5_000) + "`".repeat(5_000) + "<".repeat(5_000);
    long start = System.nanoTime();
    assertEquals(hostile, RichTextMarkdown.toBlock(hostile).text());
    assertTrue(System.nanoTime() - start < 5_000_000_000L);
  }
}
