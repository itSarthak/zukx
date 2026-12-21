package com.zukx.features.mcp.markdown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import org.junit.jupiter.api.Test;

/** Stored text is exported on every read, so no content may make that slow or overflow. */
class RichTextCostTest {
  private static final int MANY = 100_000;

  private static String export(String text, String richText) {
    return assertTimeoutPreemptively(
        Duration.ofSeconds(1), () -> RichTextMarkdown.fromBlock(text, richText));
  }

  @Test
  void manyAngleBracketsAndAnUnbalancedQuote() {
    String brackets = "<".repeat(MANY) + "\"";
    assertEquals("\\<".repeat(MANY) + "\"", export(brackets, brackets));
  }

  @Test
  void manyTagsThatNeverClose() {
    for (String opening : new String[] {"<a", "<a \"", "<a '\">"}) {
      String markup = opening.repeat(MANY) + "\"";
      export(markup, markup);
    }
  }

  @Test
  void manyNeighboursWithTheSameFormatting() {
    assertEquals("**" + "x".repeat(MANY) + "**", export("x".repeat(MANY), "<b>x</b>".repeat(MANY)));
  }

  @Test
  void farTooDeeplyNestedFormatting() {
    assertEquals("**x**", export("x", "<b>".repeat(MANY) + "x" + "</b>".repeat(MANY)));
    assertEquals("x", export("x", "<a>".repeat(MANY) + "x" + "</i>".repeat(MANY)));
  }

  @Test
  void veryLongPlainLines() {
    String words = "word ".repeat(MANY);
    assertEquals(words, export(words, null));
    String spaces = " ".repeat(5 * MANY) + "x";
    assertEquals(spaces, export(spaces, null));
    String numbers = "1. ".repeat(MANY);
    assertEquals("1\\. " + "1. ".repeat(MANY - 1), export(numbers, null));
  }

  @Test
  void aVeryLongLineThatAlmostMakesATableRule() {
    for (String run : new String[] {"-", "|-", ":-"}) {
      String line = run.repeat(MANY) + "x";
      assertEquals(line, export(line, null), run);
    }
  }
}
