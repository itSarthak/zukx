package com.zukx.features.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.support.AgentTokens;
import com.zukx.support.EngagementWorld;
import com.zukx.support.McpClient;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpRequest;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class McpExchangeIT {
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
  void aSessionClientInitializesListsToolsAndCallsOne() throws Exception {
    String token = AgentTokens.create(world, world.reader()).value();
    var client = new McpClient(base, token);
    var initialized = client.connect();
    assertEquals(McpClient.STATEFUL_VERSION, initialized.path("protocolVersion").asText());
    assertTrue(initialized.path("capabilities").has("tools"));
    assertEquals(16, client.request("tools/list", "{}").path("result").path("tools").size());
    assertTrue(client.ok("get_profile", "{}").path("setupComplete").asBoolean());

    var end =
        client.send(
            HttpRequest.newBuilder(base.resolve("/mcp"))
                .header("Authorization", "Bearer " + token)
                .header("Mcp-Session-Id", client.session())
                .header("Mcp-Protocol-Version", McpClient.STATEFUL_VERSION)
                .DELETE()
                .build());
    assertEquals(200, end.statusCode());
  }

  @Test
  void aStatelessClientNeedsNoHandshakeOrSession() throws Exception {
    var client =
        new McpClient(base, AgentTokens.create(world, world.reader(), "posts:write").value());

    var discovered = client.stateless("server/discover", null, "{}");
    assertEquals(200, discovered.statusCode(), discovered.body());
    assertTrue(
        client
            .message(discovered)
            .path("result")
            .path("supportedVersions")
            .toString()
            .contains(McpClient.STATELESS_VERSION));

    var listed = client.stateless("tools/list", null, "{}");
    assertEquals(16, client.message(listed).path("result").path("tools").size(), listed.body());

    var called =
        client.stateless(
            "tools/call", "get_profile", "{\"name\":\"get_profile\",\"arguments\":{}}");
    assertEquals(200, called.statusCode(), called.body());
    assertTrue(called.headers().firstValue("Mcp-Session-Id").isEmpty());
    var result = client.message(called).path("result");
    assertTrue(
        json.readTree(McpClient.text(result)).path("setupComplete").asBoolean(), called.body());

    var written =
        client.stateless(
            "tools/call",
            "create_draft",
            "{\"name\":\"create_draft\",\"arguments\":"
                + "{\"client_request_id\":\"stateless\",\"markdown\":\"# Hi\"}}");
    var draft = json.readTree(McpClient.text(client.message(written).path("result")));
    assertEquals(2, draft.path("revision").asLong(), written.body());

    var anonymous = new McpClient(base, null).stateless("tools/list", null, "{}");
    assertEquals(401, anonymous.statusCode());
  }
}
