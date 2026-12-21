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
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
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
  void anAccountHoldsAtMostTenSessionsAndTheOldestGoesFirst() throws Exception {
    UUID author = world.reader();
    var first = client(author);
    var second = client(author);
    var other = client(world.reader());
    String theirs = open(other);
    long before = held();
    var sessions = new ArrayList<String>();
    for (int i = 0; i < 12; i++) {
      sessions.add(open(i % 2 == 0 ? first : second));
    }
    assertEquals(10, held() - before);
    assertTrue(!holds(sessions.get(0)) && !holds(sessions.get(1)));
    assertTrue(holds(sessions.get(2)) && holds(sessions.get(11)) && holds(theirs));

    // Using a session keeps it: the next one to go is the one left alone longest.
    first.session(sessions.get(2));
    first.request("ping", "{}");
    first.session(null);
    open(first);
    assertTrue(holds(sessions.get(2)) && !holds(sessions.get(3)));

    // An evicted client carries on: an unknown session id is accepted.
    second.session(sessions.get(0));
    assertTrue(second.request("tools/list", "{}").has("result"));
    assertEquals(10, held() - before);
  }

  @Test
  void aMessageThatNeverInitializesLeavesNoSession() throws Exception {
    var client = client(world.reader());
    long before = held();
    for (String body :
        new String[] {
          "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}",
          "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}",
          "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
              + "\"params\":{\"protocolVersion\":\"2025-11-25\",\"clientInfo\":\"agent\"}}",
          "{\"jsonrpc\":\"1.0\",\"id\":1,\"method\":\"ping\"}",
          "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"nonsense\"}"
        }) {
      client.send(client.post(body).build());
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

  @Test
  void holdsAtMostTwentyRequestsOpenForAnAccount() throws Exception {
    UUID author = world.reader();
    String token = AgentTokens.create(world, author).value();
    var client = new McpClient(base, token);
    client.connect();
    var get =
        HttpRequest.newBuilder(base.resolve("/mcp"))
            .header("Authorization", "Bearer " + token)
            .header("Accept", "text/event-stream")
            .header("Mcp-Session-Id", client.session())
            .header("Mcp-Protocol-Version", McpClient.STATEFUL_VERSION)
            .build();
    var streams = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    try {
      var waiting = new ArrayList<CompletableFuture<?>>();
      for (int i = 0; i < 20; i++) {
        waiting.add(streams.sendAsync(get, BodyHandlers.ofInputStream()));
      }
      Thread.sleep(500);
      var refused = client.send(client.post(ping(0)).build());
      assertEquals(429, refused.statusCode());
      assertTrue(refused.headers().firstValue("Retry-After").isPresent());
    } finally {
      streams.shutdownNow();
    }
    int status = 0;
    for (int i = 0; i < 50 && status != 200; i++) {
      Thread.sleep(100);
      status = client.send(client.post(ping(0)).build()).statusCode();
    }
    assertEquals(200, status, "closing the streams frees their places");
  }

  @Test
  void theOldSseTransportIsNotServed() throws Exception {
    String token = AgentTokens.create(world, world.reader()).value();
    var client = new McpClient(base, token);
    long before = held();
    var stream =
        HttpRequest.newBuilder(base.resolve("/mcp/sse"))
            .header("Authorization", "Bearer " + token)
            .header("Accept", "text/event-stream")
            .build();
    var http = HttpClient.newHttpClient();
    try {
      var response = http.send(stream, BodyHandlers.ofInputStream());
      assertEquals(404, response.statusCode());
    } finally {
      http.shutdownNow();
    }
    assertEquals(before, held());
  }
}
