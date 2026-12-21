package com.zukx.features.mcp;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.support.EngagementWorld;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class AccessTokensResourceTest {
  private static final String PATH = "/me/access-tokens";

  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @TestHTTPResource URI base;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  EngagementWorld world;

  @BeforeEach
  void world() {
    world = new EngagementWorld(database, json, base, key);
  }

  private static String body(String name, int days, String... scopes) {
    var quoted = new StringBuilder();
    for (String scope : scopes) {
      quoted.append(quoted.isEmpty() ? "" : ",").append('"').append(scope).append('"');
    }
    return "{\"name\":\"%s\",\"expiresInDays\":%d,\"scopes\":[%s]}".formatted(name, days, quoted);
  }

  private HttpResponse<String> post(UUID author, String body) throws Exception {
    return world.call(author, "POST", PATH, body);
  }

  private JsonNode create(UUID author, String name) throws Exception {
    var response = post(author, body(name, 90, "posts:read"));
    assertEquals(201, response.statusCode(), response.body());
    return world.read(response);
  }

  private JsonNode items(UUID author) throws Exception {
    var response = world.call(author, "GET", PATH, null);
    assertEquals(200, response.statusCode(), response.body());
    return world.read(response).path("items");
  }

  private void update(String sql, Object... inputs) throws SQLException {
    try (var connection = database.getConnection();
        var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < inputs.length; i++) {
        statement.setObject(i + 1, inputs[i]);
      }
      statement.executeUpdate();
    }
  }

  private void expire(JsonNode token) throws SQLException {
    update(
        "UPDATE access_tokens SET expires_at = now() - interval '1 minute' WHERE id = ?",
        UUID.fromString(token.path("id").asText()));
  }

  @Test
  void createReturnsTheTokenOnceAndStoresOnlyItsHash() throws Exception {
    UUID author = world.reader();
    var before = OffsetDateTime.now();
    var response = post(author, body("  Laptop agent ", 30, "posts:publish", "posts:write"));
    assertEquals(201, response.statusCode(), response.body());
    assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
    var created = world.read(response);
    String token = created.path("token").asText();
    assertTrue(token.matches("zkx_pat_[A-Za-z0-9_-]{43}"), "token format");
    assertEquals(token.substring(0, 12), created.path("tokenPrefix").asText());
    assertEquals("Laptop agent", created.path("name").asText());
    assertEquals(
        "[\"posts:read\",\"posts:write\",\"posts:publish\"]", created.path("scopes").toString());
    assertTrue(created.has("lastUsedAt") && created.path("lastUsedAt").isNull());
    var lifetime =
        Duration.between(
            OffsetDateTime.parse(created.path("createdAt").asText()),
            OffsetDateTime.parse(created.path("expiresAt").asText()));
    assertEquals(Duration.ofDays(30), lifetime);
    assertTrue(
        OffsetDateTime.parse(created.path("createdAt").asText()).isAfter(before.minusMinutes(1)));

    byte[] expected =
        MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement(
                "SELECT token_hash, row_to_json(t)::text AS document FROM access_tokens t"
                    + " WHERE id = ?")) {
      query.setObject(1, UUID.fromString(created.path("id").asText()));
      try (var row = query.executeQuery()) {
        assertTrue(row.next());
        assertArrayEquals(expected, row.getBytes("token_hash"));
        assertFalse(row.getString("document").contains(token), "no column holds the plain token");
      }
    }
  }

  @Test
  void everyTokenIsDifferentAndReadIsAlwaysIncluded() throws Exception {
    UUID author = world.reader();
    var first = world.read(post(author, body("one", 365)));
    var second = world.read(post(author, body("two", 90, "posts:read", "posts:read")));
    assertNotEquals(first.path("token").asText(), second.path("token").asText());
    assertEquals("[\"posts:read\"]", first.path("scopes").toString());
    assertEquals("[\"posts:read\"]", second.path("scopes").toString());
  }

  @Test
  void listShowsOwnUnrevokedTokensNewestFirstWithoutValues() throws Exception {
    UUID author = world.reader();
    UUID other = world.reader();
    var oldest = create(author, "oldest");
    var revoked = create(author, "revoked");
    var newest = create(author, "newest");
    create(other, "not mine");
    expire(oldest);
    assertEquals(
        204,
        world.call(author, "DELETE", PATH + "/" + revoked.path("id").asText(), null).statusCode());

    var items = items(author);
    assertEquals(2, items.size(), items.toString());
    assertEquals(newest.path("id").asText(), items.get(0).path("id").asText());
    assertEquals(oldest.path("id").asText(), items.get(1).path("id").asText());
    assertTrue(
        OffsetDateTime.parse(items.get(1).path("expiresAt").asText())
            .isBefore(OffsetDateTime.now()),
        "an expired token stays listed with its expiry");
    for (JsonNode item : items) {
      var names = new ArrayList<String>();
      item.fieldNames().forEachRemaining(names::add);
      assertEquals(
          List.of("id", "name", "tokenPrefix", "scopes", "createdAt", "expiresAt", "lastUsedAt"),
          names);
    }
  }

  @Test
  void revokingIsOwnerOnlyAndIdempotent() throws Exception {
    UUID author = world.reader();
    UUID other = world.reader();
    var token = create(author, "mine");
    String path = PATH + "/" + token.path("id").asText();

    assertEquals(404, world.call(other, "DELETE", path, null).statusCode());
    assertEquals(1, items(author).size());
    assertEquals(
        404, world.call(author, "DELETE", PATH + "/" + UUID.randomUUID(), null).statusCode());
    assertEquals(404, world.call(author, "DELETE", PATH + "/not-a-uuid", null).statusCode());
    assertEquals(204, world.call(author, "DELETE", path, null).statusCode());
    assertEquals(204, world.call(author, "DELETE", path, null).statusCode());
    assertEquals(0, items(author).size());
  }

  @Test
  void allowsTenActiveTokensAndCountsOnlyActiveOnes() throws Exception {
    UUID author = world.reader();
    var tokens = new ArrayList<JsonNode>();
    for (int i = 0; i < 10; i++) {
      tokens.add(create(author, "token " + i));
    }
    var refused = post(author, body("eleventh", 90, "posts:read"));
    assertEquals(409, refused.statusCode(), refused.body());
    assertEquals("CONFLICT", world.read(refused).path("code").asText());
    assertEquals(
        "You already have 10 active tokens. Revoke one first.",
        world.read(refused).path("fieldErrors").path("tokens").asText());

    expire(tokens.get(0));
    create(author, "replaces the expired one");
    assertEquals(409, post(author, body("still full", 90, "posts:read")).statusCode());
    assertEquals(
        204,
        world
            .call(author, "DELETE", PATH + "/" + tokens.get(1).path("id").asText(), null)
            .statusCode());
    create(author, "replaces the revoked one");
  }

  @Test
  void concurrentCreatesCannotPassTheLimit() throws Exception {
    UUID author = world.reader();
    for (int i = 0; i < 8; i++) {
      create(author, "token " + i);
    }
    try (var http = HttpClient.newHttpClient()) {
      var requests = new ArrayList<CompletableFuture<HttpResponse<String>>>();
      for (int i = 0; i < 6; i++) {
        var request =
            com.zukx.support.EngagementApi.send(
                base, key, author, "POST", PATH, body("race", 90, "posts:read"));
        requests.add(http.sendAsync(request, BodyHandlers.ofString()));
      }
      var statuses = requests.stream().map(future -> future.join().statusCode()).sorted().toList();
      assertEquals(List.of(201, 201, 409, 409, 409, 409), statuses);
    }
  }

  @Test
  void rejectsInvalidValuesWithAMessagePerField() throws Exception {
    UUID author = world.reader();
    var cases =
        List.of(
            new String[] {"{\"expiresInDays\":90,\"scopes\":[]}", "name"},
            new String[] {body("   ", 90, "posts:read"), "name"},
            new String[] {body("n".repeat(61), 90, "posts:read"), "name"},
            new String[] {body("line\\nbreak", 90, "posts:read"), "name"},
            new String[] {body("ok", 31, "posts:read"), "expiresInDays"},
            new String[] {"{\"name\":\"ok\",\"scopes\":[]}", "expiresInDays"},
            new String[] {body("ok", 90, "posts:delete"), "scopes"},
            new String[] {"{\"name\":\"ok\",\"expiresInDays\":90,\"scopes\":[null]}", "scopes"});
    for (String[] input : cases) {
      var response = post(author, input[0]);
      assertEquals(422, response.statusCode(), input[0] + " -> " + response.body());
      assertTrue(
          world.read(response).path("fieldErrors").path(input[1]).isTextual(), response.body());
    }
    assertEquals(422, post(author, "null").statusCode());
    assertEquals(201, post(author, body("n".repeat(60), 90)).statusCode());
    assertEquals(1, items(author).size());
  }

  @Test
  void anAuthorWhoHasNotFinishedSetupMayCreateATokenLikeOtherAccountSettings() throws Exception {
    UUID author = world.reader();
    update("UPDATE authors SET handle = NULL, sample_completed = false WHERE id = ?", author);
    create(author, "early");
  }

  @Test
  void onlyTheSignedInFrontendReachesTheseRoutesNeverAPersonalToken() throws Exception {
    UUID author = world.reader();
    var created = create(author, "agent");
    String token = created.path("token").asText();
    try (var http = HttpClient.newHttpClient()) {
      for (var request :
          List.of(
              pat(token, "GET", PATH, null),
              pat(token, "POST", PATH, body("minted by a token", 90, "posts:read")),
              pat(token, "DELETE", PATH + "/" + created.path("id").asText(), null),
              pat(token, "GET", "/me", null),
              HttpRequest.newBuilder(base.resolve("/api/v1" + PATH)).GET().build())) {
        assertEquals(401, http.send(request, BodyHandlers.ofString()).statusCode());
      }
    }
    assertEquals(401, world.call(null, "GET", PATH, null).statusCode(), "guest assertion");
    assertEquals(1, items(author).size());
  }

  private HttpRequest pat(String token, String method, String path, String body) {
    return HttpRequest.newBuilder(base.resolve("/api/v1" + path))
        .header("Authorization", "Bearer " + token)
        .header("Content-Type", "application/json")
        .method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body))
        .build();
  }
}
