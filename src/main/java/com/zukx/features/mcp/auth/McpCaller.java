package com.zukx.features.mcp.auth;

import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.security.runtime.QuarkusPrincipal;
import io.quarkus.security.runtime.QuarkusSecurityIdentity;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;

/**
 * The author an agent acts for, the token it used and what that token allows. This is the only
 * source of the account id in an MCP tool.
 */
public record McpCaller(UUID account, UUID tokenId, Set<Scope> scopes) {
  private static final String TOKEN_ID = "zukx.tokenId";

  SecurityIdentity identity() {
    var identity =
        QuarkusSecurityIdentity.builder()
            .setPrincipal(new QuarkusPrincipal(account.toString()))
            .addAttribute(TOKEN_ID, tokenId);
    scopes.forEach(scope -> identity.addRole(scope.value()));
    return identity.build();
  }

  /** Fails unless the identity was established from a personal access token. */
  public static McpCaller of(SecurityIdentity identity) {
    if (identity == null || !(identity.getAttribute(TOKEN_ID) instanceof UUID tokenId)) {
      throw new IllegalStateException("No personal access token identity");
    }
    var scopes = EnumSet.noneOf(Scope.class);
    identity.getRoles().forEach(role -> Scope.of(role).ifPresent(scopes::add));
    return new McpCaller(UUID.fromString(identity.getPrincipal().getName()), tokenId, scopes);
  }
}
