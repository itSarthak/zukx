package com.zukx.features.mcp.auth;

import io.quarkus.security.AuthenticationFailedException;
import io.quarkus.security.identity.IdentityProviderManager;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.security.identity.request.AuthenticationRequest;
import io.quarkus.vertx.http.runtime.security.ChallengeData;
import io.quarkus.vertx.http.runtime.security.HttpAuthenticationMechanism;
import io.quarkus.vertx.http.runtime.security.HttpCredentialTransport;
import io.quarkus.vertx.http.runtime.security.HttpSecurityUtils;
import io.smallrye.mutiny.Uni;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.Set;

/**
 * {@code Authorization: Bearer zkx_pat_...} on the MCP endpoint, and nowhere else. A credential
 * that does not check out leaves the request anonymous, so the endpoint's permission refuses it
 * exactly like a request with no credential: one bare {@code 401}, with nothing about the reason.
 * Other paths are left alone, so the frontend's signed assertions on {@code /api/v1} are untouched
 * and a personal access token opens nothing there. Image upload links (stage 3) must therefore live
 * outside {@code /mcp}, for example under {@code /api/v1/mcp-uploads/{id}}, authenticated by the
 * single-use link.
 */
@ApplicationScoped
public class McpBearerAuthentication implements HttpAuthenticationMechanism {
  private static final String ENDPOINT = "/mcp";
  private static final String SCHEME = "Bearer ";

  @Override
  public Uni<SecurityIdentity> authenticate(
      RoutingContext context, IdentityProviderManager identityProviders) {
    String header = context.request().getHeader("Authorization");
    if (!isEndpoint(context)
        || header == null
        || !header.regionMatches(true, 0, SCHEME, 0, SCHEME.length())) {
      return Uni.createFrom().nullItem();
    }
    var request = new AccessTokenAuthenticationRequest(header.substring(SCHEME.length()));
    HttpSecurityUtils.setRoutingContextAttribute(request, context);
    return identityProviders
        .authenticate(request)
        .onFailure(AuthenticationFailedException.class)
        .recoverWithNull();
  }

  @Override
  public Uni<ChallengeData> getChallenge(RoutingContext context) {
    return isEndpoint(context)
        ? Uni.createFrom().item(new ChallengeData(401, "WWW-Authenticate", "Bearer"))
        : Uni.createFrom().nullItem();
  }

  @Override
  public Set<Class<? extends AuthenticationRequest>> getCredentialTypes() {
    return Set.of(AccessTokenAuthenticationRequest.class);
  }

  @Override
  public Uni<HttpCredentialTransport> getCredentialTransport(RoutingContext context) {
    return Uni.createFrom()
        .item(new HttpCredentialTransport(HttpCredentialTransport.Type.AUTHORIZATION, "bearer"));
  }

  private static boolean isEndpoint(RoutingContext context) {
    String path = context.normalizedPath();
    return path.equals(ENDPOINT) || path.startsWith(ENDPOINT + "/");
  }
}
