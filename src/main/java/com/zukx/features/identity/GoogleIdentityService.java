package com.zukx.features.identity;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.features.media.DefaultAvatars;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@ApplicationScoped
public class GoogleIdentityService {
  public static final String AUTHORIZATION_URL = "https://accounts.google.com/o/oauth2/v2/auth";
  private static final Base64.Encoder BASE64 = Base64.getUrlEncoder().withoutPadding();
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final byte[] TRANSACTION_CONTEXT =
      "zukx-google-oauth-v1".getBytes(StandardCharsets.US_ASCII);

  @Inject ObjectMapper json;
  @Inject AgroalDataSource database;
  @Inject GoogleTokenExchange google;
  @Inject DefaultAvatars defaultAvatars;

  @ConfigProperty(name = "zukx.google.client-id")
  Optional<String> clientId;

  @ConfigProperty(name = "zukx.google.client-secret")
  Optional<String> clientSecret;

  @ConfigProperty(name = "zukx.google.redirect-uri")
  URI redirect;

  @ConfigProperty(name = "zukx.google.transaction-duration", defaultValue = "300")
  int duration;

  @ConfigProperty(name = "zukx.auth.oauth-state-secret")
  Optional<String> stateSecret;

  @ConfigProperty(name = "zukx.auth.signup-mode")
  String signupMode;

  Started start() {
    String application = configured(clientId);
    configured(clientSecret);
    String callback = callbackUri();
    if (duration < 1 || duration > 300) {
      throw new WebApplicationException(503);
    }
    var transaction =
        new Transaction(
            randomToken(),
            randomToken(),
            randomToken(),
            callback,
            Instant.now().getEpochSecond() + duration);
    try {
      String query =
          form(
              Map.of(
                  "response_type",
                  "code",
                  "scope",
                  "openid email profile",
                  "client_id",
                  application,
                  "redirect_uri",
                  callback,
                  "state",
                  transaction.state(),
                  "nonce",
                  transaction.nonce(),
                  "code_challenge_method",
                  "S256",
                  "code_challenge",
                  BASE64.encodeToString(
                      MessageDigest.getInstance("SHA-256")
                          .digest(transaction.verifier().getBytes(StandardCharsets.US_ASCII)))));
      byte[] iv = new byte[12];
      RANDOM.nextBytes(iv);
      byte[] sealed = cipher(Cipher.ENCRYPT_MODE, iv).doFinal(json.writeValueAsBytes(transaction));
      return new Started(
          AUTHORIZATION_URL + "?" + query,
          BASE64.encodeToString(
              ByteBuffer.allocate(iv.length + sealed.length).put(iv).put(sealed).array()));
    } catch (WebApplicationException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new WebApplicationException(503);
    }
  }

  SignedIn complete(Callback input) throws SQLException {
    if (input == null
        || blank(input.code())
        || input.code().length() > 2048
        || blank(input.state())
        || input.state().length() > 128
        || blank(input.transaction())
        || input.transaction().length() > 2048) {
      throw new WebApplicationException(401);
    }
    Transaction transaction = open(input.transaction());
    if (transaction.expiresAt() <= Instant.now().getEpochSecond()
        || !transaction.redirect().equals(callbackUri())
        || !MessageDigest.isEqual(
            transaction.state().getBytes(StandardCharsets.UTF_8),
            input.state().getBytes(StandardCharsets.UTF_8))) {
      throw new WebApplicationException(401);
    }
    var verified =
        google.exchange(
            input.code(),
            transaction.verifier(),
            transaction.nonce(),
            transaction.redirect(),
            configured(clientId),
            configured(clientSecret));
    return resolveAuthor(verified);
  }

  private SignedIn resolveAuthor(GoogleTokenExchange.VerifiedIdentity identity)
      throws SQLException {
    String email = identity.email().strip().toLowerCase(Locale.ROOT);
    if (email.length() > 320 || !email.matches("[^\\s@]+@[^\\s@]+")) {
      throw new WebApplicationException(401);
    }
    if (!signupMode.equals("open") && !signupMode.equals("closed")) {
      throw new WebApplicationException(503);
    }
    Resolved resolved = lookupOrCreate(identity, email);
    if (resolved.created()) {
      // Only the sign-in that created the account; later sign-ins and removals are left alone.
      // Runs after the connection above is released so a burst of first logins cannot starve the
      // pool.
      defaultAvatars.assign(resolved.signedIn().authorId());
    }
    return resolved.signedIn();
  }

  private Resolved lookupOrCreate(GoogleTokenExchange.VerifiedIdentity identity, String email)
      throws SQLException {
    try (var connection = database.getConnection()) {
      if (signupMode.equals("closed")) {
        try (var statement =
            connection.prepareStatement(
                "SELECT id, setup_step FROM authors WHERE email = ? AND google_subject = ?")) {
          statement.setString(1, email);
          statement.setString(2, identity.subject());
          try (var result = statement.executeQuery()) {
            if (!result.next()) {
              throw new WebApplicationException(401);
            }
            return new Resolved(
                new SignedIn(result.getObject(1, UUID.class), result.getInt(2)), false);
          }
        }
      }
      try (var statement =
          connection.prepareStatement(
              """
          INSERT INTO authors (id, email, google_subject, first_name, last_name, display_name)
          VALUES (?, ?, ?, ?, ?, ?)
          ON CONFLICT (email) DO UPDATE SET google_subject = authors.google_subject,
              display_name = coalesce(authors.display_name, EXCLUDED.display_name)
          WHERE authors.google_subject = EXCLUDED.google_subject
          RETURNING id, setup_step, (xmax = 0) AS inserted
          """)) {
        statement.setObject(1, UUID.randomUUID());
        statement.setString(2, email);
        statement.setString(3, identity.subject());
        statement.setString(4, profileName(identity.firstName()));
        statement.setString(5, profileName(identity.lastName()));
        statement.setString(6, displayName(identity));
        try (var result = statement.executeQuery()) {
          if (!result.next()) {
            throw new WebApplicationException(401);
          }
          return new Resolved(
              new SignedIn(result.getObject(1, UUID.class), result.getInt(2)),
              result.getBoolean(3));
        }
      }
    }
  }

  private Transaction open(String seal) {
    try {
      byte[] encrypted = Base64.getUrlDecoder().decode(seal);
      if (encrypted.length <= 12 + 16) {
        throw new IllegalArgumentException();
      }
      var input = ByteBuffer.wrap(encrypted);
      byte[] iv = new byte[12];
      input.get(iv);
      byte[] body = new byte[input.remaining()];
      input.get(body);
      return json.readValue(cipher(Cipher.DECRYPT_MODE, iv).doFinal(body), Transaction.class);
    } catch (WebApplicationException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new WebApplicationException(401);
    }
  }

  private Cipher cipher(int mode, byte[] iv) throws Exception {
    byte[] secret = configured(stateSecret).getBytes(StandardCharsets.UTF_8);
    if (secret.length < 32) {
      throw new WebApplicationException(503);
    }
    byte[] key = MessageDigest.getInstance("SHA-256").digest(secret);
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
    cipher.updateAAD(TRANSACTION_CONTEXT);
    return cipher;
  }

  private String callbackUri() {
    if (!(redirect.toString().equals("http://localhost:3000/api/auth/callback/google")
        || ("https".equals(redirect.getScheme())
            && redirect.getHost() != null
            && "/api/auth/callback/google".equals(redirect.getRawPath())
            && redirect.getRawUserInfo() == null
            && redirect.getRawQuery() == null
            && redirect.getRawFragment() == null))) {
      throw new WebApplicationException(503);
    }
    return redirect.toString();
  }

  private static String profileName(String value) {
    if (value == null) {
      return null;
    }
    String name = value.strip();
    return name.substring(
        0, name.offsetByCodePoints(0, Math.min(80, name.codePointCount(0, name.length()))));
  }

  /** The Google profile name shown to other readers; never derived from the email. */
  private static String displayName(GoogleTokenExchange.VerifiedIdentity identity) {
    String name = profileName(identity.name());
    if (name == null || name.isEmpty()) {
      name =
          profileName(
              ((identity.firstName() == null ? "" : identity.firstName())
                      + " "
                      + (identity.lastName() == null ? "" : identity.lastName()))
                  .strip());
    }
    return name == null || name.isEmpty() ? null : name;
  }

  private static String randomToken() {
    byte[] bytes = new byte[32];
    RANDOM.nextBytes(bytes);
    return BASE64.encodeToString(bytes);
  }

  private static String configured(Optional<String> value) {
    return value
        .filter(setting -> !setting.isBlank())
        .orElseThrow(() -> new WebApplicationException(503));
  }

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }

  static String form(Map<String, String> inputs) {
    return inputs.entrySet().stream()
        .map(
            e ->
                URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)
                    + "="
                    + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
        .collect(Collectors.joining("&"));
  }

  public record Started(String authorizationUrl, String transaction) {}

  public record Callback(String code, String state, String transaction) {}

  public record SignedIn(UUID authorId, int setupStep) {}

  private record Resolved(SignedIn signedIn, boolean created) {}

  private record Transaction(
      String state, String nonce, String verifier, String redirect, long expiresAt) {}
}
