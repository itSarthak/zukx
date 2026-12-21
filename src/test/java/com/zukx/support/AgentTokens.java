package com.zukx.support;

import java.util.UUID;

/** Creates personal access tokens the way the Settings screen does. */
public final class AgentTokens {
  private AgentTokens() {}

  public static Token create(EngagementWorld world, UUID author, String... scopes)
      throws Exception {
    var quoted = new StringBuilder();
    for (String scope : scopes) {
      quoted.append(quoted.isEmpty() ? "" : ",").append('"').append(scope).append('"');
    }
    var response =
        world.call(
            author,
            "POST",
            "/me/access-tokens",
            "{\"name\":\"test\",\"expiresInDays\":90,\"scopes\":[%s]}".formatted(quoted));
    if (response.statusCode() != 201) {
      throw new AssertionError("Expected 201 but was " + response.statusCode() + response.body());
    }
    var created = world.read(response);
    return new Token(UUID.fromString(created.path("id").asText()), created.path("token").asText());
  }

  public record Token(UUID id, String value) {}
}
