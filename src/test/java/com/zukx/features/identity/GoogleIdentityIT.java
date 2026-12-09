package com.zukx.features.identity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zukx.support.AuthorPublishingFixtures;
import com.zukx.support.EngagementApi;
import com.zukx.support.OwnerApi;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

@QuarkusTest
@QuarkusTestResource(
    value = GoogleIdentityIT.ProviderFixture.class,
    restrictToAnnotatedClass = true)
class GoogleIdentityIT {
  private static final String CALLBACK = "http://localhost:3000/api/auth/callback/google";
  private static final String CLIENT_ID = "fixture.apps.googleusercontent.com";
  private static final Map<String, ExchangeInput> EXCHANGES = new ConcurrentHashMap<>();

  @TestHTTPResource URI base;
  @Inject ObjectMapper json;
  @Inject AgroalDataSource database;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String serviceSigningKey;

  @Test
  void acceptsVerifiedSignupAndBindsExistingEmailToTheSameSubject() throws Exception {
    String email = UUID.randomUUID() + "@example.test";
    try (var client = HttpClient.newHttpClient()) {
      var created = complete(client, email, "subject-a", true, false);
      assertEquals(200, created.statusCode());
      String authorId = json.readTree(created.body()).path("authorId").asText();
      UUID.fromString(authorId);
      var same = complete(client, email, "subject-a", true, false);
      assertEquals(authorId, json.readTree(same.body()).path("authorId").asText());
      var wrong = complete(client, email, "subject-b", true, false);
      assertEquals(401, wrong.statusCode());
      assertFalse(wrong.body().contains(email));
      assertFalse(wrong.body().contains("subject-b"));

      var renamed = complete(client, "changed-" + email, "subject-a", true, false);
      assertEquals(200, renamed.statusCode());
      assertNotEquals(authorId, json.readTree(renamed.body()).path("authorId").asText());
      assertEquals(
          401, complete(client, "unverified-" + email, "subject-a", false, false).statusCode());
      assertEquals(
          401, complete(client, "wrong-nonce-" + email, "subject-a", true, true).statusCode());
    }
  }

  @Test
  void signsInAReaderWithoutAHandleAndKeepsTheGoogleDisplayName() throws Exception {
    String email = UUID.randomUUID() + "@example.test";
    try (var client = HttpClient.newHttpClient()) {
      var created = complete(client, email, "reader-subject", true, false);
      assertEquals(200, created.statusCode());
      var body = json.readTree(created.body());
      UUID reader = UUID.fromString(body.path("authorId").asText());
      assertEquals(1, body.path("setupStep").asInt(), "A reader stays at the first setup step");

      try (var connection = database.getConnection();
          var row =
              connection.prepareStatement(
                  "SELECT handle, display_name FROM authors WHERE id = ?")) {
        row.setObject(1, reader);
        try (var rows = row.executeQuery()) {
          assertTrue(rows.next());
          assertEquals(null, rows.getString("handle"));
          assertEquals("Mira Writer", rows.getString("display_name"));
        }
        try (var rename =
            connection.prepareStatement(
                "UPDATE authors SET display_name = 'Chosen' WHERE id = ?")) {
          rename.setObject(1, reader);
          rename.executeUpdate();
        }
      }
      complete(client, email, "reader-subject", true, false);

      var viewer =
          client.send(
              EngagementApi.get(base, serviceSigningKey, reader, "/me/viewer"),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(200, viewer.statusCode());
      assertEquals(
          "Chosen",
          json.readTree(viewer.body()).path("displayName").asText(),
          "A later sign-in must not overwrite the stored display name");
      assertFalse(viewer.body().contains(email));

      var engagement =
          client.send(
              EngagementApi.get(
                  base, serviceSigningKey, reader, "/posts/" + UUID.randomUUID() + "/engagement"),
              HttpResponse.BodyHandlers.discarding());
      assertEquals(404, engagement.statusCode(), "A handle-less account is a valid reader");
    }
  }

  @Test
  void givesAFirstTimeAccountADefaultAvatarOnceAndNeverReappliesIt() throws Exception {
    String email = UUID.randomUUID() + "@example.test";
    try (var client = HttpClient.newHttpClient()) {
      UUID account =
          UUID.fromString(
              json.readTree(complete(client, email, "avatar-subject", true, false).body())
                  .path("authorId")
                  .asText());
      UUID avatar = profileImage(account);
      assertNotNull(avatar, "A first sign-in assigns a default profile image");

      try (var connection = database.getConnection();
          var row =
              connection.prepareStatement(
                  "SELECT owner_author_id, mime_type, storage_key FROM assets WHERE id = ?")) {
        row.setObject(1, avatar);
        try (var rows = row.executeQuery()) {
          assertTrue(rows.next(), "The image is a stored asset");
          assertEquals(account, rows.getObject("owner_author_id", UUID.class));
          assertEquals("image/png", rows.getString("mime_type"));
          assertTrue(rows.getString("storage_key").endsWith("/" + avatar));
        }
      }
      var served =
          client.send(
              OwnerApi.request(base, serviceSigningKey, account, "/assets/" + avatar + "/content")
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.ofByteArray());
      assertEquals(200, served.statusCode(), "The owner can read the default image back");
      assertEquals(
          "image/png", served.headers().firstValue("content-type").orElse(""), "It is a PNG");

      complete(client, email, "avatar-subject", true, false);
      assertEquals(avatar, profileImage(account), "A later sign-in keeps the same image");

      try (var connection = database.getConnection();
          var clear =
              connection.prepareStatement(
                  "UPDATE authors SET profile_image_asset_id = NULL WHERE id = ?")) {
        clear.setObject(1, account);
        clear.executeUpdate();
      }
      complete(client, email, "avatar-subject", true, false);
      assertNull(profileImage(account), "A reader who removed the image does not get one back");
    }
  }

  @Test
  void eachNewAccountOwnsItsOwnCopyOfTheAvatar() throws Exception {
    try (var client = HttpClient.newHttpClient()) {
      var images = new java.util.HashSet<UUID>();
      for (int i = 0; i < 3; i++) {
        String email = UUID.randomUUID() + "@example.test";
        UUID account =
            UUID.fromString(
                json.readTree(complete(client, email, "copy-" + i, true, false).body())
                    .path("authorId")
                    .asText());
        images.add(profileImage(account));
      }
      assertEquals(3, images.size(), "Assets are per account, never shared between accounts");
    }
  }

  private UUID profileImage(UUID account) throws Exception {
    try (var connection = database.getConnection();
        var row =
            connection.prepareStatement(
                "SELECT profile_image_asset_id FROM authors WHERE id = ?")) {
      row.setObject(1, account);
      try (var rows = row.executeQuery()) {
        assertTrue(rows.next());
        return rows.getObject(1, UUID.class);
      }
    }
  }

  @Test
  void refusesMismatchedOrExpiredStateBeforeExchangingACode() throws Exception {
    try (var client = HttpClient.newHttpClient()) {
      var choice = start(client);
      String code = UUID.randomUUID().toString();
      EXCHANGES.put(
          code,
          new ExchangeInput(
              choice.authorization(), code + "@example.test", "expired", true, false));
      var request = Map.of("code", code, "state", "mismatch", "transaction", choice.transaction());
      var mismatched = post(client, "complete", request);
      assertEquals(401, mismatched.statusCode());
      assertFalse(mismatched.body().contains(code));
      Thread.sleep(5200);
      assertEquals(
          401,
          post(
                  client,
                  "complete",
                  Map.of(
                      "code",
                      code,
                      "state",
                      choice.authorization().get("state"),
                      "transaction",
                      choice.transaction()))
              .statusCode());
      assertTrue(EXCHANGES.remove(code) != null, "The provider must receive neither request");
    }
  }

  private HttpResponse<String> complete(
      HttpClient client, String email, String subject, boolean verified, boolean wrongNonce)
      throws Exception {
    var choice = start(client);
    String code = UUID.randomUUID().toString();
    EXCHANGES.put(
        code, new ExchangeInput(choice.authorization(), email, subject, verified, wrongNonce));
    try {
      return post(
          client,
          "complete",
          Map.of(
              "code",
              code,
              "state",
              choice.authorization().get("state"),
              "transaction",
              choice.transaction()));
    } finally {
      EXCHANGES.remove(code);
    }
  }

  private Started start(HttpClient client) throws Exception {
    var response = post(client, "start", Map.of());
    assertEquals(200, response.statusCode());
    JsonNode value = json.readTree(response.body());
    Map<String, String> query =
        parameters(URI.create(value.path("authorizationUrl").asText()).getRawQuery());
    assertEquals(CALLBACK, query.get("redirect_uri"));
    assertEquals("S256", query.get("code_challenge_method"));
    assertTrue(query.get("state").length() >= 32);
    assertTrue(query.get("nonce").length() >= 32);
    return new Started(query, value.path("transaction").asText());
  }

  private HttpResponse<String> post(HttpClient client, String action, Map<String, ?> body)
      throws Exception {
    return client.send(
        HttpRequest.newBuilder(base.resolve("/api/v1/internal/auth/google/" + action))
            .header(
                "Authorization",
                "Bearer "
                    + AuthorPublishingFixtures.serviceAssertion(
                        serviceSigningKey, "zukx-backend", ""))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  static Map<String, String> parameters(String form) {
    var result = new HashMap<String, String>();
    for (String entry : form.split("&")) {
      String[] pair = entry.split("=", 2);
      result.put(
          URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
          URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
    }
    return result;
  }

  record Started(Map<String, String> authorization, String transaction) {}

  record ExchangeInput(
      Map<String, String> authorization,
      String email,
      String subject,
      boolean verified,
      boolean wrongNonce) {}

  public static class ProviderFixture implements QuarkusTestResourceLifecycleManager {
    private final ObjectMapper json = new ObjectMapper();
    private HttpServer server;
    private KeyPair keys;

    @Override
    public Map<String, String> start() {
      try {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keys = generator.generateKeyPair();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", this::token);
        server.createContext("/keys", this::keys);
        server.start();
        String address = "http://127.0.0.1:" + server.getAddress().getPort();
        return Map.of(
            "zukx.google.token-endpoint", address + "/token",
            "zukx.google.keys-endpoint", address + "/keys",
            "zukx.google.transaction-duration", "5");
      } catch (Exception failure) {
        throw new IllegalStateException("Could not start the Google fixture", failure);
      }
    }

    @Override
    public void stop() {
      if (server != null) {
        server.stop(0);
      }
    }

    private void token(HttpExchange exchange) throws IOException {
      try (exchange) {
        var input =
            parameters(
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        ExchangeInput fixture = EXCHANGES.remove(input.get("code"));
        if (fixture == null
            || !CALLBACK.equals(input.get("redirect_uri"))
            || !CLIENT_ID.equals(input.get("client_id"))
            || !fixture
                .authorization()
                .get("code_challenge")
                .equals(
                    encode(
                        MessageDigest.getInstance("SHA-256")
                            .digest(
                                input.get("code_verifier").getBytes(StandardCharsets.UTF_8))))) {
          exchange.sendResponseHeaders(400, -1);
          return;
        }
        long now = Instant.now().getEpochSecond();
        var claims =
            new HashMap<String, Object>(
                Map.of(
                    "iss",
                    "https://accounts.google.com",
                    "aud",
                    CLIENT_ID,
                    "sub",
                    fixture.subject(),
                    "email",
                    fixture.email(),
                    "email_verified",
                    fixture.verified(),
                    "name",
                    "Mira Writer",
                    "given_name",
                    "Mira",
                    "family_name",
                    "Writer",
                    "iat",
                    now,
                    "exp",
                    now + 120));
        claims.put("nonce", fixture.wrongNonce() ? "wrong" : fixture.authorization().get("nonce"));
        String unsigned =
            encode(json.writeValueAsBytes(Map.of("alg", "RS256", "kid", "fixture-key")))
                + "."
                + encode(json.writeValueAsBytes(claims));
        var signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(keys.getPrivate());
        signature.update(unsigned.getBytes(StandardCharsets.US_ASCII));
        respond(exchange, Map.of("id_token", unsigned + "." + encode(signature.sign())));
      } catch (Exception failure) {
        throw new IOException("Provider fixture failed", failure);
      }
    }

    private void keys(HttpExchange exchange) throws IOException {
      try (exchange) {
        var key = (RSAPublicKey) keys.getPublic();
        respond(
            exchange,
            Map.of(
                "keys",
                new Object[] {
                  Map.of(
                      "kid",
                      "fixture-key",
                      "kty",
                      "RSA",
                      "alg",
                      "RS256",
                      "n",
                      unsigned(key.getModulus()),
                      "e",
                      unsigned(key.getPublicExponent()))
                }));
      }
    }

    private void respond(HttpExchange exchange, Map<String, ?> value) throws IOException {
      byte[] result = json.writeValueAsBytes(value);
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(200, result.length);
      exchange.getResponseBody().write(result);
    }

    private static String unsigned(BigInteger value) {
      byte[] bytes = value.toByteArray();
      return encode(bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes);
    }

    private static String encode(byte[] bytes) {
      return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
  }
}
