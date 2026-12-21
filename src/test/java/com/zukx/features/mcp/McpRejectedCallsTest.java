package com.zukx.features.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.support.AgentTokens;
import com.zukx.support.EngagementWorld;
import com.zukx.support.McpClient;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Calls the MCP library turns away never reach a tool, and are logged all the same. */
@QuarkusTest
class McpRejectedCallsTest {
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @TestHTTPResource URI base;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  private final List<String> lines = new CopyOnWriteArrayList<>();
  private final Handler handler =
      new Handler() {
        @Override
        public void publish(LogRecord record) {
          if (record.getMessage().startsWith("operation=mcp_tool ")) {
            lines.add(record.getMessage());
          }
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
      };

  private UUID author;
  private AgentTokens.Token token;
  private McpClient client;

  @BeforeEach
  void connect() throws Exception {
    var world = new EngagementWorld(database, json, base, key);
    author = world.reader();
    token = AgentTokens.create(world, author);
    client = new McpClient(base, token.value());
    client.connect();
    Logger.getLogger("com.zukx.features.mcp").addHandler(handler);
  }

  @AfterEach
  void stopListening() {
    Logger.getLogger("com.zukx.features.mcp").removeHandler(handler);
  }

  private String line(String tool, String outcome) {
    return "operation=mcp_tool tool=%s tokenId=%s accountId=%s outcome=%s"
        .formatted(tool, token.id(), author, outcome);
  }

  /** A rejected call is logged when its response ends, which may be just after it arrives. */
  private void assertLogged(String... expected) throws InterruptedException {
    for (int i = 0; i < 100 && lines.size() < expected.length; i++) {
      Thread.sleep(20);
    }
    Thread.sleep(100);
    assertEquals(List.of(expected), lines);
  }

  private void call(String params) throws Exception {
    client.request("tools/call", params);
  }

  @Test
  void anUnknownToolIsLoggedWithoutTheNameItAsked() throws Exception {
    call("{\"name\":\"drop\\noperation=forged secret-name\",\"arguments\":{}}");
    assertLogged(line("unknown", "REJECTED"));
  }

  /** The library never answers such a call, so the server refuses it itself. */
  @Test
  void aCallWithoutANameIsRefusedAndLogged() throws Exception {
    for (String params : new String[] {"{}", "{\"name\":null,\"arguments\":{}}"}) {
      var response = send(params);
      assertEquals(400, response.statusCode(), response.body());
    }
    assertLogged(line("unknown", "REJECTED"), line("unknown", "REJECTED"));
  }

  @Test
  void aCallTheLibraryCannotReadIsLogged() throws Exception {
    send("{\"name\":7}");
    send("[\"secret\"]");
    send("{\"name\":\"get_profile\",\"arguments\":\"secret\"}");
    assertLogged(
        line("unknown", "REJECTED"), line("unknown", "REJECTED"), line("get_profile", "REJECTED"));
  }

  private HttpResponse<String> send(String params) throws Exception {
    return client.send(
        client
            .post(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":"
                    + params
                    + "}")
            .header("Mcp-Protocol-Version", McpClient.STATEFUL_VERSION)
            .timeout(Duration.ofSeconds(5))
            .build());
  }

  @Test
  void missingAndWronglyTypedArgumentsAreLoggedWithoutTheirValues() throws Exception {
    call("{\"name\":\"get_post\",\"arguments\":{}}");
    call(
        "{\"name\":\"delete_block\",\"arguments\":{\"post_id\":\"secret-post\","
            + "\"revision\":\"secret-revision\",\"block_id\":\"secret-block\"}}");
    call(
        "{\"name\":\"insert_block\",\"arguments\":{\"post_id\":\"secret-post\",\"revision\":1,"
            + "\"type\":\"secret-type\"}}");
    assertLogged(
        line("get_post", "REJECTED"),
        line("delete_block", "REJECTED"),
        line("insert_block", "REJECTED"));
    assertFalse(lines.toString().contains("secret"), lines.toString());
  }

  @Test
  void aStatelessRejectedCallIsLogged() throws Exception {
    client.session(null);
    var response = client.stateless("tools/call", "nope", "{\"name\":\"nope\",\"arguments\":{}}");
    assertFalse(response.body().isEmpty());
    assertLogged(line("unknown", "REJECTED"));
  }

  @Test
  void aCallThatReachesItsToolIsLoggedOnce() throws Exception {
    client.ok("get_profile", "{}");
    client.error("get_post", "{\"post_id\":\"" + UUID.randomUUID() + "\"}");
    client.request("tools/list", "{}");
    client.session(null);
    client.stateless("tools/call", "get_profile", "{\"name\":\"get_profile\",\"arguments\":{}}");
    assertLogged(
        line("get_profile", "ok"), line("get_post", "NOT_FOUND"), line("get_profile", "ok"));
  }
}
