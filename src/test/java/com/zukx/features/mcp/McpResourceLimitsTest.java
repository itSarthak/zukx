package com.zukx.features.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.support.AgentTokens;
import com.zukx.support.EngagementWorld;
import com.zukx.support.McpClient;
import io.agroal.api.AgroalDataSource;
import io.quarkiverse.mcp.server.runtime.ConnectionManager;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.stream.StreamSupport;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What one token can make the server hold in memory. */
@QuarkusTest
class McpResourceLimitsTest {
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @Inject ConnectionManager connections;
  @TestHTTPResource URI base;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  EngagementWorld world;

  @BeforeEach
  void world() {
    world = new EngagementWorld(database, json, base, key);
  }

  private McpClient client(UUID account) throws Exception {
    return new McpClient(base, AgentTokens.create(world, account).value());
  }

  private long held() {
    return StreamSupport.stream(connections.spliterator(), false).count();
  }

  private boolean holds(String session) {
    return StreamSupport.stream(connections.spliterator(), false)
        .anyMatch(connection -> connection.id().equals(session));
  }

  private static String initialize(McpClient client, int padding) {
    return client
        .initializeBody()
        .replace("\"version\":\"1\"", "\"version\":\"1" + "x".repeat(padding) + "\"");
  }

  private static String ping(int padding) {
    return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\",\"params\":{\"pad\":\""
        + "x".repeat(padding)
        + "\"}}";
  }

  private String open(McpClient client) throws Exception {
    var response = client.send(client.post(client.initializeBody()).build());
    assertEquals(200, response.statusCode(), response.body());
    return response.headers().firstValue("Mcp-Session-Id").orElseThrow();
  }

  @Test
  void anAnonymousRequestLeavesNothingBehind() throws Exception {
    var anonymous = new McpClient(base, null);
    long before = held();
    for (int i = 0; i < 20; i++) {
      var response = anonymous.send(anonymous.post(anonymous.initializeBody()).build());
      assertEquals(401, response.statusCode());
      assertTrue(response.headers().firstValue("Mcp-Session-Id").isEmpty());
    }
    assertEquals(before, held());
  }

  @Test
  void refusesABodyOverTwoMegabytes() throws Exception {
    var client = client(world.reader());
    client.connect();
    var declared = client.send(client.post(ping(3 * 1024 * 1024)).build());
    assertEquals(413, declared.statusCode());

    byte[] large = ping(3 * 1024 * 1024).getBytes(StandardCharsets.UTF_8);
    var chunked =
        client.send(
            client
                .post("{}")
                .POST(BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(large)))
                .build());
    assertEquals(413, chunked.statusCode());

    var allowed = client.send(client.post(ping(1536 * 1024)).build());
    assertEquals(200, allowed.statusCode(), allowed.body());
  }

  @Test
  void refusesAHandshakeThatWouldBeExpensiveToKeep() throws Exception {
    var client = client(world.reader());
    long before = held();
    var response = client.send(client.post(initialize(client, 64 * 1024)).build());
    assertEquals(413, response.statusCode());
    assertEquals(before, held());
  }

  @Test
  void limitsEveryRequestOfAnAccountAcrossItsTokens() throws Exception {
    UUID author = world.reader();
    var first = client(author);
    var second = client(author);
    first.connect(); // two requests
    for (int i = 0; i < 298; i++) {
      assertEquals(200, second.send(second.post(ping(0)).build()).statusCode(), "request " + i);
    }
    HttpResponse<String> refused = first.send(first.post(ping(0)).build());
    assertEquals(429, refused.statusCode());
    long wait = Long.parseLong(refused.headers().firstValue("Retry-After").orElseThrow());
    assertTrue(wait > 0 && wait <= 60, "Retry-After " + wait);
    var stream =
        HttpRequest.newBuilder(base.resolve("/mcp"))
            .header("Authorization", "Bearer " + AgentTokens.create(world, author).value())
            .header("Mcp-Session-Id", first.session())
            .build();
    assertEquals(429, first.send(stream).statusCode());
    var other = client(world.reader());
    assertEquals(200, other.send(other.post(ping(0)).build()).statusCode());
  }
}
