package com.zukx.features.identity;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.SignedJWT;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.regex.Pattern;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@ApplicationScoped
class GoogleTokenExchange {
  private static final Duration TIMEOUT = Duration.ofSeconds(8);
  private static final Pattern MAX_AGE = Pattern.compile("(?:^|,)\\s*max-age=(\\d{1,8})(?:,|$)");
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
  private JWKSet cachedKeys;
  private long keysFetchedAt;
  private long keysExpireAt;

  @Inject ObjectMapper json;

  @ConfigProperty(
      name = "zukx.google.token-endpoint",
      defaultValue = "https://oauth2.googleapis.com/token")
  URI tokenEndpoint;

  @ConfigProperty(
      name = "zukx.google.keys-endpoint",
      defaultValue = "https://www.googleapis.com/oauth2/v3/certs")
  URI keysEndpoint;

  VerifiedIdentity exchange(
      String code, String verifier, String nonce, String redirect, String id, String secret) {
    try {
      var request =
          HttpRequest.newBuilder(tokenEndpoint)
              .timeout(TIMEOUT)
              .header("Content-Type", "application/x-www-form-urlencoded")
              .POST(
                  HttpRequest.BodyPublishers.ofString(
                      GoogleIdentityService.form(
                          Map.of(
                              "grant_type",
                              "authorization_code",
                              "code",
                              code,
                              "code_verifier",
                              verifier,
                              "redirect_uri",
                              redirect,
                              "client_id",
                              id,
                              "client_secret",
                              secret))))
              .build();
      var response = send(request);
      if (response.statusCode() != 200) {
        throw new WebApplicationException(response.statusCode() >= 500 ? 503 : 401);
      }

      String encoded = json.readTree(response.body()).path("id_token").asText();
      if (encoded.length() > 8192) {
        throw new WebApplicationException(401);
      }
      var token = SignedJWT.parse(encoded);
      var header = token.getHeader();
      if (!JWSAlgorithm.RS256.equals(header.getAlgorithm()) || header.getKeyID() == null) {
        throw new WebApplicationException(401);
      }
      var key = key(header.getKeyID());
      if (key == null || !token.verify(new RSASSAVerifier(key))) {
        throw new WebApplicationException(401);
      }
      var claims = token.getJWTClaimsSet();
      Instant now = Instant.now();
      if (!("https://accounts.google.com".equals(claims.getIssuer())
              || "accounts.google.com".equals(claims.getIssuer()))
          || !claims.getAudience().contains(id)
          || (claims.getAudience().size() != 1 && !id.equals(claims.getStringClaim("azp")))
          || (claims.getClaim("azp") != null && !id.equals(claims.getStringClaim("azp")))
          || claims.getExpirationTime() == null
          || !claims.getExpirationTime().toInstant().isAfter(now)
          || claims.getIssueTime() == null
          || claims.getIssueTime().toInstant().isAfter(now.plusSeconds(30))
          || !nonce.equals(claims.getStringClaim("nonce"))
          || !Boolean.TRUE.equals(claims.getBooleanClaim("email_verified"))
          || claims.getSubject() == null
          || claims.getSubject().isBlank()
          || claims.getSubject().length() > 255
          || claims.getStringClaim("email") == null) {
        throw new WebApplicationException(401);
      }
      return new VerifiedIdentity(
          claims.getSubject(),
          claims.getStringClaim("email"),
          claims.getStringClaim("given_name"),
          claims.getStringClaim("family_name"),
          claims.getStringClaim("name"));
    } catch (WebApplicationException failure) {
      throw failure;
    } catch (IOException failure) {
      throw new WebApplicationException(503);
    } catch (Exception failure) {
      throw new WebApplicationException(401);
    }
  }

  private synchronized RSAKey key(String id) throws Exception {
    long now = Instant.now().getEpochSecond();
    if (cachedKeys == null
        || now >= keysExpireAt
        || (cachedKeys.getKeyByKeyId(id) == null && now - keysFetchedAt >= 10)) {
      var response = send(HttpRequest.newBuilder(keysEndpoint).timeout(TIMEOUT).GET().build());
      if (response.statusCode() != 200) {
        throw new WebApplicationException(503);
      }
      cachedKeys = JWKSet.parse(response.body());
      keysFetchedAt = now;
      var match = MAX_AGE.matcher(response.headers().firstValue("cache-control").orElse(""));
      keysExpireAt = now + (match.find() ? Long.parseLong(match.group(1)) : 300);
    }
    return cachedKeys.getKeyByKeyId(id) instanceof RSAKey rsa && rsa.size() >= 2048 ? rsa : null;
  }

  private HttpResponse<String> send(HttpRequest request) throws IOException {
    try {
      return http.send(request, HttpResponse.BodyHandlers.ofString());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new WebApplicationException(503);
    }
  }

  record VerifiedIdentity(
      String subject, String email, String firstName, String lastName, String name) {}
}
