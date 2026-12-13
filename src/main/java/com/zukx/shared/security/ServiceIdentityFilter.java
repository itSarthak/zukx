package com.zukx.shared.security;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.zukx.shared.http.ApiErrorMapper;
import io.quarkus.runtime.Startup;
import io.vertx.ext.web.RoutingContext;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.ext.Provider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.Principal;
import java.time.Instant;
import java.util.Base64;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@Provider
@PreMatching
@Startup
@ApplicationScoped
@Priority(Priorities.AUTHENTICATION)
public class ServiceIdentityFilter implements ContainerRequestFilter, ContainerResponseFilter {
  private static final String OWNER = "/api/v1/me";
  private static final String INTERNAL = "/api/v1/internal";
  private static final String POSTS = "/api/v1/posts";

  /** Routing-context key holding the signed anonymous visitor id (the {@code vid} claim). */
  public static final String VISITOR = "zukx.visitor";

  /** Set to "true" when the BFF minted the visitor id because the browser sent no cookie. */
  public static final String VISITOR_FRESH = "zukx.visitor.fresh";

  /** Keyed hash of the day, IP and User-Agent, signed by the BFF; never the IP itself. */
  public static final String VISITOR_FINGERPRINT = "zukx.visitor.fingerprint";

  private static final String ISSUER = "zukx-frontend";
  private static final String AUDIENCE = "zukx-backend";
  private static final long MAX_ASSERTION_AGE = 60;
  private static final Pattern TOKEN =
      Pattern.compile("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+");
  private static final Pattern FINGERPRINT = Pattern.compile("[0-9a-f]{64}");
  private static final Pattern UUID = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
  private final SecretKeySpec signingKey;
  private final ObjectReader json;

  @Inject RoutingContext context;

  @Inject
  public ServiceIdentityFilter(
      ObjectMapper mapper, @ConfigProperty(name = "zukx.auth.service-signing-secret") String key) {
    byte[] bytes = key.getBytes(StandardCharsets.UTF_8);
    if (bytes.length < 32) {
      throw new IllegalStateException("The service signing secret must contain at least 32 bytes");
    }
    signingKey = new SecretKeySpec(bytes, "HmacSHA256");
    json =
        mapper
            .reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
  }

  @Override
  public void filter(ContainerRequestContext request) {
    String path = context.normalizedPath();
    if (!path.startsWith("/api/v1/")) {
      return;
    }
    ApiErrorMapper.correlationId(context);
    context.put(ApiErrorMapper.OPERATION, operation(path));
    boolean owner = isInside(path, OWNER);
    boolean internal = isInside(path, INTERNAL);
    // Engagement routes are service-only. Reads may be anonymous (no subject); writes need one.
    boolean engagement = isInside(path, POSTS);
    if (!owner && !internal && !engagement) {
      return;
    }
    JsonNode claims = verify(request.getHeaderString("Authorization"));
    String authorId = claims == null ? "" : claims.path("sub").asText("");
    boolean validSubject = UUID.matcher(authorId).matches();
    boolean anonymousRead =
        engagement && claims != null && !claims.has("sub") && "GET".equals(request.getMethod());
    // A guest may record a view or reading progress when the BFF signed a visitor id for them.
    String visitor = claims == null ? "" : claims.path("vid").asText("");
    boolean validVisitor = UUID.matcher(visitor).matches();
    boolean anonymousVisit =
        engagement
            && claims != null
            && !claims.has("sub")
            && validVisitor
            && "POST".equals(request.getMethod())
            && (path.endsWith("/view") || path.endsWith("/read-progress"));
    if (validVisitor) {
      context.put(VISITOR, visitor);
      if (claims.path("vnew").asBoolean(false)) {
        context.put(VISITOR_FRESH, "true");
      }
      String fingerprint = claims.path("fp").asText("");
      if (FINGERPRINT.matcher(fingerprint).matches()) {
        context.put(VISITOR_FINGERPRINT, fingerprint);
      }
    }
    if (claims == null
        || ((owner || engagement) && !validSubject && !anonymousRead && !anonymousVisit)) {
      request.abortWith(ApiErrorMapper.response(401, context));
      return;
    }
    boolean secure = request.getSecurityContext().isSecure();
    boolean account = (owner || engagement) && validSubject;
    request.setSecurityContext(new VerifiedIdentity(account ? authorId : ISSUER, secure, account));
  }

  @Override
  public void filter(ContainerRequestContext request, ContainerResponseContext response) {
    if (context.normalizedPath().startsWith("/api/v1/")) {
      response.getHeaders().putSingle("Cache-Control", "no-store");
      response.getHeaders().putSingle("X-Correlation-Id", ApiErrorMapper.correlationId(context));
    }
  }

  private JsonNode verify(String authorization) {
    if (authorization == null
        || authorization.length() > 4096
        || !authorization.startsWith("Bearer ")) {
      return null;
    }
    String token = authorization.substring(7);
    if (!TOKEN.matcher(token).matches()) {
      return null;
    }
    String[] parts = token.split("\\.", -1);
    Base64.Decoder decoder = Base64.getUrlDecoder();
    try {
      var mac = Mac.getInstance("HmacSHA256");
      mac.init(signingKey);
      byte[] expected =
          mac.doFinal((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
      if (!MessageDigest.isEqual(expected, decoder.decode(parts[2]))) {
        return null;
      }
      JsonNode header = json.readTree(decoder.decode(parts[0]));
      if (!"HS256".equals(header.path("alg").asText())
          || !"JWT".equals(header.path("typ").asText())) {
        return null;
      }
      JsonNode body = json.readTree(decoder.decode(parts[1]));
      if (!ISSUER.equals(body.path("iss").asText())
          || !AUDIENCE.equals(body.path("aud").asText())) {
        return null;
      }
      JsonNode issued = body.path("iat");
      JsonNode expiry = body.path("exp");
      long now = Instant.now().getEpochSecond();
      if (!issued.isIntegralNumber()
          || !issued.canConvertToLong()
          || !expiry.isIntegralNumber()
          || !expiry.canConvertToLong()) {
        return null;
      }
      long iat = issued.longValue();
      long exp = expiry.longValue();
      return iat >= now - MAX_ASSERTION_AGE
              && iat <= now + 5
              && exp > now
              && exp > iat
              && exp <= iat + MAX_ASSERTION_AGE
          ? body
          : null;
    } catch (GeneralSecurityException | IllegalArgumentException | IOException invalid) {
      return null;
    }
  }

  private static boolean isInside(String path, String prefix) {
    return path.equals(prefix) || path.startsWith(prefix + "/");
  }

  private static String operation(String path) {
    if (isInside(path, INTERNAL + "/auth/google")) {
      return "google_auth";
    }
    if (isInside(path, POSTS)) {
      if (path.endsWith("/view") || path.endsWith("/read-progress")) {
        return "readership_write";
      }
      if (path.endsWith("/readership")) {
        return "readership_read";
      }
      return path.contains("/comments")
          ? "engagement_comments"
          : path.endsWith("/like") ? "engagement_like" : "engagement_read";
    }
    if (isInside(path, OWNER + "/bookmarks")) {
      return "engagement_bookmarks";
    }
    if (isInside(path, OWNER + "/notifications")) {
      return "engagement_notifications";
    }
    if (isInside(path, OWNER + "/viewer")) {
      return "engagement_viewer";
    }
    if (isInside(path, OWNER + "/posts")) {
      return path.endsWith("/draft") ? "owner_draft_save" : "owner_posts";
    }
    if (isInside(path, OWNER + "/assets")) {
      return "owner_media";
    }
    if (isInside(path, OWNER)) {
      return "owner_profile";
    }
    return "api_request";
  }

  private record VerifiedIdentity(String name, boolean secure, boolean owner)
      implements SecurityContext {
    @Override
    public Principal getUserPrincipal() {
      return () -> name;
    }

    @Override
    public boolean isUserInRole(String role) {
      return owner ? "author".equals(role) : "service".equals(role);
    }

    @Override
    public boolean isSecure() {
      return secure;
    }

    @Override
    public String getAuthenticationScheme() {
      return "Bearer";
    }
  }
}
