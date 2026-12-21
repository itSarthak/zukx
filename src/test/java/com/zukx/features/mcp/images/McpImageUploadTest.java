package com.zukx.features.mcp.images;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.support.AgentTokens;
import com.zukx.support.EngagementWorld;
import com.zukx.support.McpClient;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** An agent makes a one-time link over MCP and sends a local file to it with a plain POST. */
@QuarkusTest
class McpImageUploadTest {
  private static final byte[] PNG = TestImageServer.PNG;
  private static final int MAX = 8 * 1024 * 1024;

  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @TestHTTPResource URI base;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  @ConfigProperty(name = "zukx.mcp.public-url")
  String publicUrl;

  final HttpClient http = HttpClient.newHttpClient();
  EngagementWorld world;
  UUID author;
  McpClient client;

  @BeforeEach
  void connect() throws Exception {
    world = new EngagementWorld(database, json, base, key);
    author = world.reader();
    client = connect(author, "posts:write");
  }

  private McpClient connect(UUID account, String... scopes) throws Exception {
    var connected = new McpClient(base, AgentTokens.create(world, account, scopes).value());
    connected.connect();
    return connected;
  }

  @Test
  void anImageUploadedThroughALinkCanBePutInAPost() throws Exception {
    var link = client.ok("create_image_upload", "{}");
    assertEquals("POST", link.path("method").asText());
    assertEquals("file", link.path("field").asText());
    String url = link.path("uploadUrl").asText();
    assertTrue(url.startsWith(publicUrl + "/api/v1/mcp-uploads/"), url);
    assertEquals(
        "curl -sS -F 'file=@/path/to/image.png' '" + url + "'", link.path("example").asText());
    assertTrue(link.path("expiresAt").asText().matches("\\d{4}-\\d\\d-\\d\\dT.*Z"));

    // No Authorization header: the link is the credential.
    var response = send(multipart(local(url).toString(), "image/png", PNG));
    assertEquals(201, response.statusCode(), response.body());
    assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
    assertTrue(response.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
    var uploaded = json.readTree(response.body());
    assertEquals("image/png", uploaded.path("mimeType").asText());
    assertEquals(PNG.length, uploaded.path("size").asInt());
    assertEquals(3, uploaded.size(), uploaded.toString());
    String asset = uploaded.path("assetId").asText();
    assertEquals(1, assets(author, asset));

    var draft = client.ok("create_draft", "{\"client_request_id\":\"with-image\"}");
    String post = draft.path("postId").asText();
    var written =
        client.ok(
            "insert_block",
            """
            {"post_id":"%s","revision":%d,"type":"image","position":"end","asset_id":"%s",\
            "alt":"A dot"}"""
                .formatted(post, draft.path("revision").asLong(), asset));
    var found = client.ok("get_post", "{\"post_id\":\"" + post + "\"}");
    var image = found.path("blocks").get(1);
    assertEquals(written.path("changedBlockIds").get(0), image.path("id"));
    assertEquals("image", image.path("type").asText());
    assertEquals(asset, image.path("assetId").asText());
    assertEquals("A dot", image.path("alt").asText());
  }

  @Test
  void aRawImageBodyIsAcceptedToo() throws Exception {
    var response =
        send(
            HttpRequest.newBuilder(link())
                .header("Content-Type", "image/png")
                .POST(BodyPublishers.ofByteArray(PNG))
                .build());
    assertEquals(201, response.statusCode(), response.body());
    assertEquals(1, assets(author, json.readTree(response.body()).path("assetId").asText()));
  }

  @Test
  void aUsedUnknownOrAlteredLinkIsNotFoundAndSaysNothing() throws Exception {
    String url = link().toString();
    assertEquals(201, send(multipart(url, "image/png", PNG)).statusCode());
    String unused = link().toString();
    for (String wrong :
        new String[] {
          url,
          unused + "a",
          unused.substring(0, unused.length() - 1),
          publicUrl + "/api/v1/mcp-uploads/" + "A".repeat(43)
        }) {
      var response = send(multipart(local(wrong).toString(), "image/png", PNG));
      assertEquals(404, response.statusCode(), wrong);
      assertEquals("", response.body(), wrong);
    }
    assertEquals(1, stored(author));
    assertEquals(201, send(multipart(local(unused).toString(), "image/png", PNG)).statusCode());
  }

  @Test
  void theImageBelongsToWhoeverMadeTheLinkWhateverTheRequestSays() throws Exception {
    UUID other = world.reader();
    var theirs = connect(other, "posts:write");
    var request = multipart(link().toString(), "image/png", PNG);
    var forged =
        HttpRequest.newBuilder(request, (name, value) -> true)
            .header(
                "Authorization",
                "Bearer " + AgentTokens.create(world, other, "posts:write").value())
            .build();
    var response = send(forged);
    assertEquals(201, response.statusCode(), response.body());
    String asset = json.readTree(response.body()).path("assetId").asText();
    assertEquals(1, assets(author, asset));
    assertEquals(0, stored(other));

    var draft = theirs.ok("create_draft", "{\"client_request_id\":\"theirs\"}");
    var refused =
        theirs.error(
            "insert_block",
            """
            {"post_id":"%s","revision":1,"type":"image","position":"end","asset_id":"%s",\
            "alt":"Not mine"}"""
                .formatted(draft.path("postId").asText(), asset));
    assertTrue(refused.contains("no image with that id"), refused);
  }

  @Test
  void appliesTheSameTypeRulesAsTheEditorAndSpendsTheLink() throws Exception {
    byte[] script =
        "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>"
            .getBytes(StandardCharsets.UTF_8);
    record Attempt(String type, byte[] body) {}
    for (var attempt :
        new Attempt[] {
          new Attempt("image/png", "not an image".getBytes(StandardCharsets.UTF_8)),
          new Attempt("image/jpeg", PNG),
          new Attempt("application/pdf", PNG),
          new Attempt("image/svg+xml", script),
          new Attempt("image/png", new byte[0])
        }) {
      String url = link().toString();
      var refused = send(multipart(url, attempt.type(), attempt.body()));
      assertEquals(422, refused.statusCode(), attempt.type() + refused.body());
      assertTrue(refused.body().contains("new upload link"), refused.body());
      assertEquals(404, send(multipart(url, "image/png", PNG)).statusCode());
    }
    assertEquals(0, stored(author));

    byte[] drawing =
        "<svg xmlns=\"http://www.w3.org/2000/svg\"><rect width=\"1\" height=\"1\"/></svg>"
            .getBytes(StandardCharsets.UTF_8);
    assertEquals(201, send(multipart(link().toString(), "image/svg+xml", drawing)).statusCode());
  }

  @Test
  void aFormWithoutTheFileFieldIsRefused() throws Exception {
    var request =
        HttpRequest.newBuilder(link())
            .header("Content-Type", "multipart/form-data; boundary=x")
            .POST(
                BodyPublishers.ofString(
                    "--x\r\nContent-Disposition: form-data; name=\"other\"\r\n\r\n1\r\n--x--\r\n"))
            .build();
    var refused = send(request);
    assertEquals(422, refused.statusCode(), refused.body());
    assertTrue(refused.body().contains("file"), refused.body());
  }

  @Test
  void refusesMoreThanEightMegabytesWithoutSpendingTheLink() throws Exception {
    String url = link().toString();
    // Far over the limit: refused from the declared length. Just over: refused from the file.
    for (int size : new int[] {MAX + 200_000, MAX + 1}) {
      var refused = send(multipart(url, "image/png", new byte[size]));
      assertEquals(413, refused.statusCode(), "size " + size);
    }
    var raw =
        send(
            HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "image/png")
                .POST(BodyPublishers.ofByteArray(new byte[MAX + 1]))
                .build());
    assertEquals(413, raw.statusCode());
    assertEquals(0, stored(author));
    assertEquals(201, send(multipart(url, "image/png", PNG)).statusCode());
  }

  @Test
  void aBrowserPageCannotUseALink() throws Exception {
    String url = link().toString();
    var request =
        HttpRequest.newBuilder(multipart(url, "image/png", PNG), (name, value) -> true)
            .header("Origin", "https://evil.example.test")
            .build();
    var refused = send(request);
    assertEquals(403, refused.statusCode());
    assertEquals(201, send(multipart(url, "image/png", PNG)).statusCode());
  }

  @Test
  void onlyPostingSpendsALink() throws Exception {
    URI url = link();
    assertEquals(405, send(HttpRequest.newBuilder(url).build()).statusCode());
    assertEquals(201, send(multipart(url.toString(), "image/png", PNG)).statusCode());
  }

  @Test
  void aRevokedTokensLinksStopWorking() throws Exception {
    var token = AgentTokens.create(world, author, "posts:write");
    var revoked = new McpClient(base, token.value());
    revoked.connect();
    String url =
        local(revoked.ok("create_image_upload", "{}").path("uploadUrl").asText()).toString();
    assertEquals(
        204, world.call(author, "DELETE", "/me/access-tokens/" + token.id(), null).statusCode());
    assertEquals(404, send(multipart(url, "image/png", PNG)).statusCode());
    assertEquals(0, stored(author));
  }

  @Test
  void needsThePermissionToEditAndAFinishedAccount() throws Exception {
    var reader = connect(author);
    var refused = reader.error("create_image_upload", "{}");
    assertTrue(refused.contains("posts:write"), refused);

    UUID unfinished = world.reader();
    try (var connection = database.getConnection();
        var update = connection.prepareStatement("UPDATE authors SET handle = NULL WHERE id = ?")) {
      update.setObject(1, unfinished);
      update.executeUpdate();
    }
    var early = connect(unfinished, "posts:write").error("create_image_upload", "{}");
    assertTrue(early.startsWith("Finish setup"), early);
  }

  @Test
  void holdsFiveUnusedLinksForAnAccount() throws Exception {
    var links = new ArrayList<URI>();
    for (int i = 0; i < 5; i++) {
      links.add(link());
    }
    var refused = client.error("create_image_upload", "{}");
    assertTrue(refused.contains("5 unused upload links"), refused);
    assertEquals(201, send(multipart(links.get(0).toString(), "image/png", PNG)).statusCode());
    client.ok("create_image_upload", "{}");
  }

  @Test
  void keepsTheAccountsStorageQuota() throws Exception {
    try (var connection = database.getConnection();
        var insert =
            connection.prepareStatement(
                "INSERT INTO assets (id, owner_author_id, storage_key, mime_type, size_bytes)"
                    + " SELECT gen_random_uuid(), ?, 'minio/' || gen_random_uuid(), 'image/png', 1"
                    + " FROM generate_series(1, 300)")) {
      insert.setObject(1, author);
      insert.executeUpdate();
    }
    var refused = send(multipart(link().toString(), "image/png", PNG));
    assertEquals(422, refused.statusCode());
    assertTrue(refused.body().contains("Storage limit reached"), refused.body());
  }

  @Test
  void sharesTheEditorsUploadRateLimit() throws Exception {
    for (int i = 0; i < 20; i++) {
      assertEquals(201, send(multipart(link().toString(), "image/png", PNG)).statusCode());
    }
    var limited = send(multipart(link().toString(), "image/png", PNG));
    assertEquals(429, limited.statusCode());
    assertTrue(limited.headers().firstValue("Retry-After").isPresent());
  }

  @Test
  void logsWhoUploadedButNeverTheLink() throws Exception {
    var lines = new CopyOnWriteArrayList<String>();
    var handler =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            lines.add(record.getMessage());
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    var root = Logger.getLogger("com.zukx");
    root.addHandler(handler);
    String url;
    try {
      url = link().toString();
      send(multipart(url, "image/png", PNG));
      send(multipart(url, "image/png", PNG));
    } finally {
      root.removeHandler(handler);
    }
    String all = lines.toString();
    assertTrue(all.contains("operation=mcp_image_upload tokenId="), all);
    assertTrue(all.contains("accountId=" + author + " outcome=ok"), all);
    assertFalse(all.contains(url.substring(url.lastIndexOf('/') + 1)), all);
  }

  @Test
  void theToolsInputIsEmpty() throws Exception {
    for (JsonNode tool : client.request("tools/list", "{}").path("result").path("tools")) {
      if (tool.path("name").asText().equals("create_image_upload")) {
        assertEquals(0, tool.path("inputSchema").path("properties").size(), tool.toString());
        assertTrue(tool.path("description").asText().contains("curl"), tool.toString());
        return;
      }
    }
    throw new AssertionError("create_image_upload is not offered");
  }

  private URI link() throws Exception {
    return local(client.ok("create_image_upload", "{}").path("uploadUrl").asText());
  }

  /** The link's path on this test server, which does not run at the public address. */
  private URI local(String uploadUrl) {
    return base.resolve(URI.create(uploadUrl).getRawPath());
  }

  private static HttpRequest multipart(String url, String type, byte[] content) throws Exception {
    var body = new ByteArrayOutputStream();
    body.write(
        ("--zukx\r\nContent-Disposition: form-data; name=\"file\"; filename=\"image\"\r\n"
                + "Content-Type: "
                + type
                + "\r\n\r\n")
            .getBytes(StandardCharsets.US_ASCII));
    body.write(content);
    body.write("\r\n--zukx--\r\n".getBytes(StandardCharsets.US_ASCII));
    return HttpRequest.newBuilder(URI.create(url))
        .header("Content-Type", "multipart/form-data; boundary=zukx")
        .POST(BodyPublishers.ofByteArray(body.toByteArray()))
        .build();
  }

  private HttpResponse<String> send(HttpRequest request) throws Exception {
    return http.send(request, BodyHandlers.ofString());
  }

  private long assets(UUID owner, String asset) throws SQLException {
    return world.count(
        "SELECT count(*) FROM assets WHERE owner_author_id = ? AND id = ?",
        owner,
        UUID.fromString(asset));
  }

  private long stored(UUID owner) throws SQLException {
    return world.count("SELECT count(*) FROM assets WHERE owner_author_id = ?", owner);
  }
}
