package com.zukx.features.mcp;

/**
 * A refusal a tool wants the agent to read. {@code code} goes to the log; the message goes to the
 * agent and must say what to do, without quoting content.
 */
public class McpToolFailure extends RuntimeException {
  private final String code;

  public McpToolFailure(String code, String message) {
    super(message);
    this.code = code;
  }

  public String code() {
    return code;
  }
}
