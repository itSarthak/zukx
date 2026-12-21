package com.zukx.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.concurrent.atomic.AtomicInteger;

/** A minimal Streamable HTTP client that behaves like the agent clients do. */
public final class McpClient {
  public static final String STATEFUL_VERSION = "2025-11-25";
  public static final String STATELESS_VERSION = "2026-07-28";

  private final HttpClient http = HttpClient.newHttpClient();
  private final ObjectMapper json = new ObjectMapper();
  private final AtomicInteger ids = new AtomicInteger();
  private final URI endpoint;
  private final String token;
  private String session;

  public McpClient(URI base, String token) {
    this.endpoint = base.resolve("/mcp");
    this.token = token;
  }

  public String session() {
    return session;
  }

  public void session(String id) {
    this.session = id;
  }

  public HttpRequest.Builder post(String body) {
    var request =
        HttpRequest.newBuilder(endpoint)
            .header("Accept", "application/json, text/event-stream")
            .header("Content-Type", "application/json")
            .POST(BodyPublishers.ofString(body));
    if (token != null) {
      request.header("Authorization", "Bearer " + token);
    }
    if (session != null) {
      request.header("Mcp-Session-Id", session);
    }
    return request;
  }

  public HttpResponse<String> send(HttpRequest request) throws Exception {
    return http.send(request, BodyHandlers.ofString());
  }

  public String initializeBody() {
    return """
        {"jsonrpc":"2.0","id":%d,"method":"initialize","params":{"protocolVersion":"%s",\
        "capabilities":{},"clientInfo":{"name":"test-agent","version":"1"}}}"""
        .formatted(ids.incrementAndGet(), STATEFUL_VERSION);
  }

  /** The handshake of clients that keep a session. Returns the initialize result. */
  public JsonNode connect() throws Exception {
    var response = send(post(initializeBody()).build());
    check(response, 200);
    session = response.headers().firstValue("Mcp-Session-Id").orElseThrow();
    var result = message(response).path("result");
    check(
        send(
            post("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}")
                .header("Mcp-Protocol-Version", STATEFUL_VERSION)
                .build()),
        202);
    return result;
  }

  /** A request inside the session opened by {@link #connect()}. Returns the whole message. */
  public JsonNode request(String method, String params) throws Exception {
    var response =
        send(post(body(method, params)).header("Mcp-Protocol-Version", STATEFUL_VERSION).build());
    check(response, 200);
    return message(response);
  }

  /** Calls a tool and returns its {@code result}: {@code content} and {@code isError}. */
  public JsonNode call(String tool, String arguments) throws Exception {
    var message =
        request("tools/call", "{\"name\":\"%s\",\"arguments\":%s}".formatted(tool, arguments));
    if (!message.has("result")) {
      throw new AssertionError("Expected a tool result but was " + message);
    }
    return message.path("result");
  }

  /** The text of a successful tool result, parsed as JSON. */
  public JsonNode ok(String tool, String arguments) throws Exception {
    var result = call(tool, arguments);
    if (result.path("isError").asBoolean()) {
      throw new AssertionError("Tool " + tool + " failed: " + text(result));
    }
    return json.readTree(text(result));
  }

  /** The message of a failed tool result. */
  public String error(String tool, String arguments) throws Exception {
    var result = call(tool, arguments);
    if (!result.path("isError").asBoolean()) {
      throw new AssertionError("Tool " + tool + " unexpectedly succeeded: " + text(result));
    }
    return text(result);
  }

  /** A 2026-07-28 request: no handshake and no session, described by headers and {@code _meta}. */
  public HttpResponse<String> stateless(String method, String name, String params)
      throws Exception {
    var object = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(params);
    var meta = object.putObject("_meta");
    meta.put("io.modelcontextprotocol/protocolVersion", STATELESS_VERSION);
    meta.putObject("io.modelcontextprotocol/clientCapabilities");
    meta.putObject("io.modelcontextprotocol/clientInfo")
        .put("name", "test-agent")
        .put("version", "1");
    var request =
        post(body(method, object.toString()))
            .header("Mcp-Protocol-Version", STATELESS_VERSION)
            .header("Mcp-Method", method);
    if (name != null) {
      request.header("Mcp-Name", name);
    }
    return send(request.build());
  }

  /** The JSON-RPC message in a plain JSON or a server-sent events response. */
  public JsonNode message(HttpResponse<String> response) throws Exception {
    String type = response.headers().firstValue("Content-Type").orElse("");
    if (!type.startsWith("text/event-stream")) {
      return json.readTree(response.body());
    }
    JsonNode last = null;
    for (String line : response.body().split("\n")) {
      if (line.startsWith("data:")) {
        var data = json.readTree(line.substring(5));
        if (data.has("id")) {
          last = data;
        }
      }
    }
    if (last == null) {
      throw new AssertionError("No message in " + response.body());
    }
    return last;
  }

  public static String text(JsonNode result) {
    return result.path("content").path(0).path("text").asText();
  }

  private String body(String method, String params) {
    return "{\"jsonrpc\":\"2.0\",\"id\":%d,\"method\":\"%s\",\"params\":%s}"
        .formatted(ids.incrementAndGet(), method, params);
  }

  private static void check(HttpResponse<String> response, int status) {
    if (response.statusCode() != status) {
      throw new AssertionError(
          "Expected " + status + " but was " + response.statusCode() + " " + response.body());
    }
  }
}
