package com.zukx.features.publishing;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.regex.Pattern;

public final class ReadTime {
  private static final Pattern WORD = Pattern.compile("(?U)\\S+");

  /** Shortest active time that counts as a read: half the reading time, 10 s to 20 min. */
  public static final int MIN_THRESHOLD_SECONDS = 10;

  public static final int MAX_THRESHOLD_SECONDS = 20 * 60;

  private ReadTime() {}

  public static int threshold(int readSeconds) {
    return Math.min(MAX_THRESHOLD_SECONDS, Math.max(MIN_THRESHOLD_SECONDS, (readSeconds + 1) / 2));
  }

  public static int seconds(JsonNode blocks) {
    long words = 0;
    long codeWords = 0;
    int images = 0;
    int imageSeconds = 0;
    for (var block : blocks) {
      switch (block.path("type").asText()) {
        case "text",
                "heading",
                "subheading",
                "subtitle",
                "kicker",
                "block-quote",
                "pull-quote",
                "bulleted-list",
                "numbered-list" ->
            words += words(block);
        case "code" -> codeWords += words(block);
        case "image" -> imageSeconds += Math.max(3, 12 - images++);
        default -> {}
      }
    }
    return imageSeconds + (int) Math.ceil((words + 2 * codeWords) * 60.0 / 220);
  }

  private static long words(JsonNode block) {
    return WORD.matcher(block.path("text").asText()).results().count();
  }
}
