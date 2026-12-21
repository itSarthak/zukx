package com.zukx.features.mcp;

import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/** Every block type the editor has, as its drafts store them. */
public enum BlockType implements ToolChoices.WireValue {
  TEXT,
  HEADING,
  SUBHEADING,
  SUBTITLE,
  KICKER,
  BLOCK_QUOTE,
  PULL_QUOTE,
  BULLETED_LIST,
  NUMBERED_LIST,
  CODE,
  PRIVATE_NOTE,
  TK_REMINDER,
  TABLE,
  DIVIDER,
  IMAGE,
  HTML_EMBED,
  URL_EMBED;

  @Override
  @JsonValue
  public String value() {
    return name().toLowerCase(Locale.ROOT).replace('_', '-');
  }

  /** Whether the block is words the author types: it has text and may be aligned. */
  boolean isText() {
    return compareTo(TABLE) < 0;
  }

  static BlockType of(String value) {
    return valueOf(value.toUpperCase(Locale.ROOT).replace('-', '_'));
  }
}
