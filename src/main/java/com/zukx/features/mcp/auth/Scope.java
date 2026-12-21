package com.zukx.features.mcp.auth;

import java.util.Optional;

/** What a personal access token allows. {@code posts:read} is part of every token. */
public enum Scope {
  POSTS_READ("posts:read"),
  POSTS_WRITE("posts:write"),
  POSTS_PUBLISH("posts:publish");

  private final String value;

  Scope(String value) {
    this.value = value;
  }

  /** The name used in the database, the API and messages to agents. */
  public String value() {
    return value;
  }

  public static Optional<Scope> of(String value) {
    for (Scope scope : values()) {
      if (scope.value.equals(value)) {
        return Optional.of(scope);
      }
    }
    return Optional.empty();
  }
}
