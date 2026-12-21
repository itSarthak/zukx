package com.zukx.features.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.support.AgentTokens;
import com.zukx.support.AuthorPublishingFixtures;
import com.zukx.support.EngagementWorld;
import com.zukx.support.McpClient;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class McpAuthenticationTest {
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

  @Test
  void aValidTokenInitializesASession() throws Exception {
    var token = AgentTokens.create(world, world.reader());
    var client = new McpClient(base, token.value());
    var result = client.connect();
    assertEquals("zukx", result.path("serverInfo").path("name").asText());
    assertTrue(result.path("instructions").asText().contains("revision"));
    assertNotNull(client.session());
  }

  @Test
  void everyOtherCredentialGetsTheSameBare401() throws Exception {
    UUID author = world.reader();
    var expired = AgentTokens.create(world, author);
    update(
        "UPDATE access_tokens SET expires_at = now() - interval '1 second' WHERE id = ?",
        expired.id());
    var revoked = AgentTokens.create(world, author);
    assertEquals(
        204, world.call(author, "DELETE", "/me/access-tokens/" + revoked.id(), null).statusCode());

    var refused = new ArrayList<HttpResponse<String>>();
    for (String token :
        new String[] {
          null,
          "",
          "not-a-token",
          "zkx_pat_tooshort",
          "zkx_pat_" + "A".repeat(43),
          expired.value(),
          revoked.value(),
          AuthorPublishingFixtures.serviceAssertion(key, "zukx-backend", author.toString())
        }) {
      var client = new McpClient(base, token);
      refused.add(client.send(client.post(client.initializeBody()).build()));
    }
    var client = new McpClient(base, null);
    refused.add(
        client.send(
            client
                .post(client.initializeBody())
                .header("Authorization", "Basic dXNlcjpw")
                .build()));

    for (var response : refused) {
      assertEquals(401, response.statusCode(), response.body());
      assertEquals(
          List.of("Bearer"), response.headers().allValues("WWW-Authenticate"), response.body());
      assertEquals("", response.body(), "no detail about why");
      assertTrue(response.headers().firstValue("Mcp-Session-Id").isEmpty());
    }
  }

  @Test
  void everyPathAndMethodOfTheEndpointNeedsAToken() throws Exception {
    var client = new McpClient(base, null);
    for (String path : new String[] {"/mcp", "/mcp/", "/mcp/sse", "/mcp/messages/abc"}) {
      for (String method : new String[] {"GET", "POST", "DELETE"}) {
        var request =
            HttpRequest.newBuilder(base.resolve(path))
                .header("Accept", "application/json, text/event-stream")
                .method(method, BodyPublishers.noBody())
                .build();
        assertEquals(401, client.send(request).statusCode(), method + " " + path);
      }
    }
  }

  @Test
  void revocationStopsAnOpenSession() throws Exception {
    UUID author = world.reader();
    var token = AgentTokens.create(world, author);
    var client = new McpClient(base, token.value());
    client.connect();
    assertTrue(client.request("tools/list", "{}").has("result"));
    world.call(author, "DELETE", "/me/access-tokens/" + token.id(), null);
    var response =
        client.send(
            client.post("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/list\"}").build());
    assertEquals(401, response.statusCode());
  }

  @Test
  void aSessionIdIsNotACredential() throws Exception {
    var client = new McpClient(base, AgentTokens.create(world, world.reader()).value());
    client.connect();
    var other = new McpClient(base, null);
    other.session(client.session());
    var response =
        other.send(other.post("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/list\"}").build());
    assertEquals(401, response.statusCode());
  }

  @Test
  void anUnknownSessionStillWorksSoARestartedServerDoesNotStrandClients() throws Exception {
    var client = new McpClient(base, AgentTokens.create(world, world.reader()).value());
    client.session("a-session-from-before-the-restart");
    assertTrue(client.request("tools/list", "{}").path("result").has("tools"));
  }

  @Test
  void recordsLastUseAtMostOnceAnHour() throws Exception {
    var token = AgentTokens.create(world, world.reader());
    assertNull(lastUsed(token.id()));
    new McpClient(base, token.value()).connect();
    var first = lastUsed(token.id());
    assertNotNull(first);

    update(
        "UPDATE access_tokens SET last_used_at = now() - interval '59 minutes' WHERE id = ?",
        token.id());
    var recent = lastUsed(token.id());
    new McpClient(base, token.value()).connect();
    assertEquals(recent, lastUsed(token.id()));

    update(
        "UPDATE access_tokens SET last_used_at = now() - interval '61 minutes' WHERE id = ?",
        token.id());
    new McpClient(base, token.value()).connect();
    assertTrue(lastUsed(token.id()).isAfter(OffsetDateTime.now().minusMinutes(1)));
  }

  private OffsetDateTime lastUsed(UUID token) throws SQLException {
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement("SELECT last_used_at FROM access_tokens WHERE id = ?")) {
      query.setObject(1, token);
      try (var row = query.executeQuery()) {
        row.next();
        return row.getObject(1, OffsetDateTime.class);
      }
    }
  }

  private void update(String sql, UUID id) throws SQLException {
    try (var connection = database.getConnection();
        var statement = connection.prepareStatement(sql)) {
      statement.setObject(1, id);
      statement.executeUpdate();
    }
  }
}
