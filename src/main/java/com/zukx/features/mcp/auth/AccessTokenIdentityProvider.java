package com.zukx.features.mcp.auth;

import io.quarkus.security.AuthenticationFailedException;
import io.quarkus.security.identity.AuthenticationRequestContext;
import io.quarkus.security.identity.IdentityProvider;
import io.quarkus.security.identity.SecurityIdentity;
import io.smallrye.mutiny.Uni;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.SQLException;

/** Looks a token up off the event loop and turns it into an identity. */
@ApplicationScoped
public class AccessTokenIdentityProvider
    implements IdentityProvider<AccessTokenAuthenticationRequest> {
  @Inject AccessTokenService tokens;

  @Override
  public Class<AccessTokenAuthenticationRequest> getRequestType() {
    return AccessTokenAuthenticationRequest.class;
  }

  @Override
  public Uni<SecurityIdentity> authenticate(
      AccessTokenAuthenticationRequest request, AuthenticationRequestContext context) {
    return context.runBlocking(
        () -> {
          try {
            return tokens
                .authenticate(request.token())
                .map(McpCaller::identity)
                .orElseThrow(AuthenticationFailedException::new);
          } catch (SQLException unavailable) {
            throw new IllegalStateException("Token lookup failed", unavailable);
          }
        });
  }
}
