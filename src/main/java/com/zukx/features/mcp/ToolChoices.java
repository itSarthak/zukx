package com.zukx.features.mcp;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * The closed sets a tool argument can take. {@link McpEnumSchema} lists their wire values in the
 * tool's input schema, and {@link JsonValue} reads them back.
 */
public final class ToolChoices {
  private ToolChoices() {}

  /** An enum whose values are written differently from its constants. */
  public interface WireValue {
    String value();
  }

  public enum Position implements WireValue {
    START,
    END;

    @Override
    @JsonValue
    public String value() {
      return name().toLowerCase(java.util.Locale.ROOT);
    }
  }

  public enum Alignment implements WireValue {
    LEFT,
    CENTER,
    RIGHT;

    @Override
    @JsonValue
    public String value() {
      return name().toLowerCase(java.util.Locale.ROOT);
    }
  }

  /** The reader palettes, with the codes the editor stores. */
  public enum Theme implements WireValue {
    GREEN(1),
    MONOCHROME(2),
    BLUE(3);

    final int code;

    Theme(int code) {
      this.code = code;
    }

    @Override
    @JsonValue
    public String value() {
      return name().toLowerCase(java.util.Locale.ROOT);
    }

    /** Unknown codes render as monochrome. */
    static Theme of(int code) {
      return code == GREEN.code ? GREEN : code == BLUE.code ? BLUE : MONOCHROME;
    }
  }

  public enum Width implements WireValue {
    WIDE,
    NORMAL;

    @Override
    @JsonValue
    public String value() {
      return name().toLowerCase(java.util.Locale.ROOT);
    }
  }
}
