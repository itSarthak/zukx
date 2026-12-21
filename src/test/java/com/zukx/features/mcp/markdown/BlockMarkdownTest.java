package com.zukx.features.mcp.markdown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zukx.features.mcp.McpToolFailure;
import java.util.List;
import org.junit.jupiter.api.Test;

/** A whole Markdown document an agent writes, split into the editor's blocks. */
class BlockMarkdownTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String ASSET = "6f1c2a4e-9d2b-4f0a-8c36-1b2a3c4d5e6f";

  private static void reads(String markdown, String... blocks) {
    List<ObjectNode> parsed = BlockMarkdown.parse(markdown);
    var expected = List.of(blocks).stream().map(BlockMarkdownTest::json).toList();
    assertEquals(expected, List.copyOf(parsed), markdown);
  }

  private static JsonNode json(String block) {
    try {
      return JSON.readTree(block.replace('\'', '"'));
    } catch (JsonProcessingException invalid) {
      throw new AssertionError(invalid);
    }
  }

  private static void refuses(String markdown, String hint) {
    var refusal = assertThrows(McpToolFailure.class, () -> BlockMarkdown.parse(markdown), markdown);
    assertTrue(refusal.getMessage().contains(hint), refusal.getMessage());
  }

  @Test
  void readsParagraphsHeadingsQuotesAndDividers() {
    reads(
        "# Title\n\nFirst line\nstill the same paragraph\n\n## Part ##\nNext **bold**\n\n"
            + "> quoted\n> *more*\n\n---\n***\n* * *\nlast",
        "{'type':'heading','text':'Title'}",
        "{'type':'text','text':'First line\\nstill the same paragraph'}",
        "{'type':'subheading','text':'Part'}",
        "{'type':'text','text':'Next bold','richText':'Next <strong>bold</strong>'}",
        "{'type':'block-quote','text':'quoted\\nmore','richText':'quoted\\n<em>more</em>'}",
        "{'type':'divider'}",
        "{'type':'divider'}",
        "{'type':'divider'}",
        "{'type':'text','text':'last'}");
  }

  @Test
  void makesOneBlockOfEachListItem() {
    reads(
        "Intro:\n- one\n* two **b**\n+ three\n  and its second line\n\n1. first\n2. second\n\n3. third",
        "{'type':'text','text':'Intro:'}",
        "{'type':'bulleted-list','text':'one'}",
        "{'type':'bulleted-list','text':'two b','richText':'two <strong>b</strong>'}",
        "{'type':'bulleted-list','text':'three\\nand its second line'}",
        "{'type':'numbered-list','text':'first'}",
        "{'type':'numbered-list','text':'second'}",
        "{'type':'numbered-list','text':'third'}");
  }

  @Test
  void doesNotTurnANumberInsideAParagraphIntoAList() {
    reads("It was\n1986. A good year", "{'type':'text','text':'It was\\n1986. A good year'}");
  }

  @Test
  void keepsCodeExactlyAsWritten() {
    reads(
        "```java\n  int x = 1; // **not** <u>bold</u>\n\n# not a heading\n```\n~~~\n```\n~~~",
        "{'type':'code','text':'  int x = 1; // **not** <u>bold</u>\\n\\n# not a heading'}",
        "{'type':'code','text':'```'}");
  }

  @Test
  void readsPipeTablesAsPlainCells() {
    reads(
        "| Name | Note |\n|------|------|\n| a \\| b | snake_case |\n| two<br>lines |\n\nafter",
        "{'type':'table','rows':[['Name','Note'],['a | b','snake_case'],['two\\nlines','']]}",
        "{'type':'text','text':'after'}");
    reads("a | b\n--|--\n1 | 2", "{'type':'table','rows':[['a','b'],['1','2']]}");
  }

  @Test
  void readsAnImageLineAsAnImageBlock() {
    reads(
        "![A cat \\[asleep\\]](asset:" + ASSET.toUpperCase() + ")",
        "{'type':'image','assetId':'" + ASSET + "','alt':'A cat [asleep]','decorative':false}");
  }

  @Test
  void leavesRawHtmlAsText() {
    reads(
        "<div onclick=\"x()\">\nhi\n</div>",
        "{'type':'text','text':'<div onclick=\\\"x()\\\">\\nhi\\n</div>'}");
  }

  @Test
  void treatsWindowsLineEndingsAsLineEndings() {
    reads("# A\r\n\r\nb\r\n", "{'type':'heading','text':'A'}", "{'type':'text','text':'b'}");
  }

  @Test
  void returnsNoBlocksForBlankInput() {
    reads("");
    reads(" \n\n  ");
  }

  @Test
  void saysWhatItCannotRepresent() {
    refuses("### Deep", "heading levels");
    refuses("- a\n  - nested", "Nested lists");
    refuses("1. a\n   - nested", "Nested lists");
    refuses("- [ ] task", "Task lists");
    refuses("3. starts late", "numbers every list from 1");
    refuses("```\nnever closed", "not closed");
    refuses("> - item", "quote");
    refuses("> # title", "quote");
    refuses("> > deeper", "quote");
    refuses("| a |\n|:-:|\n| b |", "alignment");
    refuses("| **a** |\n|---|", "plain text");
    refuses("| a |\n|---|\n| 1 | 2 |", "more cells");
    refuses("![](asset:" + ASSET + ")", "alt");
    refuses("![a](https://a.io/x.png)", "asset:");
    refuses("![a](asset:not-a-uuid)", "asset:");
    refuses("text ![a](asset:" + ASSET + ") more", "own line");
    refuses("see [x][1]\n\n[1]: https://a.io", "Reference links");
    refuses("Para\n\n[x](ftp://a.io)", "Line 3");
  }

  @Test
  void respectsTheLimitsOfAPost() {
    refuses("a\n\n".repeat(401), "400 blocks");
    refuses("x".repeat(50_001), "50000 characters");
    refuses("| a |\n|---|\n" + "| b |\n".repeat(50), "50 rows");
    refuses("|" + "a|".repeat(21) + "\n|" + "-|".repeat(21), "20 columns");
    refuses("| " + "x".repeat(4_001) + " |\n|---|", "4000 characters");
  }

  /** Long lines must not overflow the stack or take quadratic time. */
  @Test
  void survivesHostileInput() {
    String[] hostile = {
      "[" + "a".repeat(100_000),
      "[" + "\\a".repeat(100_000),
      "- ".repeat(100_000) + "x",
      "* ".repeat(100_000),
      "|a|\n" + "|-".repeat(100_000),
      "`".repeat(100_000) + "x`",
      "<u>".repeat(30_000) + "]".repeat(100_000),
      "[".repeat(50_000) + "[x](https://a.io)".repeat(5_000),
      "[a](u (".repeat(30_000),
      "[a](u \"".repeat(30_000) + "x"
    };
    for (String markdown : hostile) {
      long start = System.nanoTime();
      try {
        BlockMarkdown.parse(markdown);
      } catch (McpToolFailure refused) {
        // Refusing is fine; crashing or stalling is not.
      }
      assertTrue(
          System.nanoTime() - start < 2_000_000_000L, "too slow: " + markdown.substring(0, 20));
    }
  }

  @Test
  void readsUnicodeLineSeparatorsAsOrdinaryCharacters() {
    reads("# a\u2028b", "{'type':'heading','text':'a\u2028b'}");
  }
}
