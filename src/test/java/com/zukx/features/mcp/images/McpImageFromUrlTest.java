package com.zukx.features.mcp.images;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.support.AgentTokens;
import com.zukx.support.EngagementWorld;
import com.zukx.support.McpClient;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.io.IOException;
import java.net.URI;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** {@code add_image_from_url}, over MCP, against a local server standing in for the internet. */
@QuarkusTest
class McpImageFromUrlTest {
  private static final byte[] PNG = TestImageServer.PNG;

  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @TestHTTPResource URI base;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  EngagementWorld world;
  UUID author;
  McpClient client;
  TestImageServer server;

  @BeforeEach
  void connect() throws Exception {
    world = new EngagementWorld(database, json, base, key);
    author = world.reader();
    client = connect(author, "posts:write");
    server = new TestImageServer();
    server.serve("/a.png", 200, PNG, "Content-Type", "image/png");
  }

  @AfterEach
  void stop() {
    server.close();
  }

  private McpClient connect(UUID account, String... scopes) throws Exception {
    var connected = new McpClient(base, AgentTokens.create(world, account, scopes).value());
    connected.connect();
    return connected;
  }

  /** Lets the application reach the local server, and nothing else internal. */
  private void reachTheTestServer() throws Exception {
    QuarkusMock.installMockForType(server.fetcher(), RemoteImageFetcher.class);
  }

  private static String url(String url) {
    return "{\"url\":\"" + url + "\"}";
  }

  private static String into(String url, JsonNode draft, String more) {
    return "{\"url\":\"%s\",\"post_id\":\"%s\",\"revision\":%d%s}"
        .formatted(url, draft.path("postId").asText(), draft.path("revision").asLong(), "," + more);
  }

  private JsonNode draft() throws Exception {
    return client.ok("create_draft", "{\"client_request_id\":\"" + UUID.randomUUID() + "\"}");
  }

  @Test
  void storesAnImageForTheAuthor() throws Exception {
    reachTheTestServer();
    // The type comes from the bytes, whatever the server calls them.
    server.serve("/misnamed", 200, PNG, "Content-Type", "text/html");
    server.redirect("/moved", "/misnamed");
    var added = client.ok("add_image_from_url", url(server.url("/moved")));
    assertEquals("image/png", added.path("mimeType").asText());
    assertEquals(PNG.length, added.path("size").asInt());
    assertTrue(added.path("inserted").isMissingNode() || added.path("inserted").isNull());
    assertEquals(
        1,
        world.count(
            "SELECT count(*) FROM assets WHERE owner_author_id = ? AND id = ?",
            author,
            UUID.fromString(added.path("assetId").asText())));

    server.serve(
        "/drawing",
        200,
        "<?xml version=\"1.0\"?><svg xmlns=\"http://www.w3.org/2000/svg\"/>".getBytes());
    assertEquals(
        "image/svg+xml",
        client.ok("add_image_from_url", url(server.url("/drawing"))).path("mimeType").asText());
  }

  @Test
  void canPutTheImageStraightIntoAPost() throws Exception {
    reachTheTestServer();
    var draft = draft();
    var added =
        client.ok(
            "add_image_from_url",
            into(server.url("/a.png"), draft, "\"position\":\"end\",\"alt\":\"A dot\""));
    var inserted = added.path("inserted");
    assertEquals(draft.path("postId"), inserted.path("postId"));
    assertTrue(inserted.path("revision").asLong() > draft.path("revision").asLong());

    var post = client.ok("get_post", "{\"post_id\":\"" + draft.path("postId").asText() + "\"}");
    var image = post.path("blocks").get(1);
    assertEquals(inserted.path("changedBlockIds").get(0), image.path("id"));
    assertEquals("image", image.path("type").asText());
    assertEquals(added.path("assetId"), image.path("assetId"));
    assertEquals("A dot", image.path("alt").asText());
  }

  @Test
  void refusesBeforeDownloadingWhatCouldNotBeInserted() throws Exception {
    reachTheTestServer();
    var draft = draft();
    String image = server.url("/a.png");
    var theirs = connect(world.reader(), "posts:write");
    var other = theirs.ok("create_draft", "{\"client_request_id\":\"theirs\"}");

    for (String[] attempt :
        new String[][] {
          {into(image, draft, "\"position\":\"end\""), "alt"},
          {into(image, draft, "\"alt\":\"x\""), "after_block_id or position"},
          {into(image, draft, "\"alt\":\"x\",\"after_block_id\":\"nope\""), "no block"},
          {into(image, other, "\"alt\":\"x\",\"position\":\"end\""), "Post not found"},
          {
            "{\"url\":\"%s\",\"post_id\":\"%s\",\"revision\":7,\"position\":\"end\",\"alt\":\"x\"}"
                .formatted(image, draft.path("postId").asText()),
            "The post changed"
          },
          {
            "{\"url\":\"%s\",\"post_id\":\"%s\",\"position\":\"end\",\"alt\":\"x\"}"
                .formatted(image, draft.path("postId").asText()),
            "revision"
          },
          {"{\"url\":\"%s\",\"alt\":\"x\"}".formatted(image), "post_id"}
        }) {
      var refused = client.error("add_image_from_url", attempt[0]);
      assertTrue(refused.contains(attempt[1]), attempt[0] + " -> " + refused);
    }
    assertEquals(List.of(), server.requested);
    assertEquals(0, stored());
  }

  @Test
  void keepsTheStoredImageWhenThePostChangedDuringTheDownload() throws Exception {
    reachTheTestServer();
    var draft = draft();
    server.handle(
        "/slow",
        exchange -> {
          try {
            client.ok(
                "insert_blocks",
                "{\"post_id\":\"%s\",\"revision\":1,\"position\":\"end\",\"markdown\":\"new\"}"
                    .formatted(draft.path("postId").asText()));
          } catch (Exception failure) {
            throw new IOException(failure);
          }
          exchange.sendResponseHeaders(200, PNG.length);
          exchange.getResponseBody().write(PNG);
        });
    var refused =
        client.error(
            "add_image_from_url",
            into(server.url("/slow"), draft, "\"position\":\"end\",\"alt\":\"x\""));
    assertEquals(1, stored());
    assertTrue(refused.contains("The post changed"), refused);
    assertTrue(refused.contains("insert_block"), refused);
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement("SELECT id FROM assets WHERE owner_author_id = ?")) {
      query.setObject(1, author);
      try (var row = query.executeQuery()) {
        row.next();
        assertTrue(refused.contains(row.getString(1)), refused);
      }
    }
  }

  @Test
  void theApplicationItselfReachesNothingInternal() throws Exception {
    try (var four = new Listener("127.0.0.1");
        var six = new Listener("::1")) {
      for (String address :
          new String[] {
            "https://127.0.0.1:" + four.port() + "/a.png",
            "https://localhost:" + four.port() + "/a.png",
            "https://[::ffff:127.0.0.1]:" + four.port() + "/a.png",
            "https://[::1]:" + six.port() + "/a.png",
            "https://169.254.169.254/latest/meta-data/",
            "https://10.0.0.1/a.png",
            "http://127.0.0.1:" + four.port() + "/a.png",
            "file:///etc/passwd"
          }) {
        var refused = client.error("add_image_from_url", url(address));
        assertTrue(refused.startsWith("url:"), address + " -> " + refused);
      }
      assertEquals(0, four.connections());
      assertEquals(0, six.connections());
    }
    assertEquals(0, stored());
  }

  @Test
  void refusesARedirectInwardsAndAnythingThatIsNotAnImage() throws Exception {
    reachTheTestServer();
    server.redirect("/inward", "https://169.254.169.254/latest/meta-data/");
    server.redirect("/plain", server.url("/a.png").replace("https://", "http://"));
    server.serve(
        "/page", 200, "<html><body>hi</body></html>".getBytes(), "Content-Type", "image/png");
    server.serve("/text", 200, "hello".getBytes(), "Content-Type", "image/png");
    server.serve("/half", 200, "\u0089PNG\r\n".getBytes(), "Content-Type", "image/png");
    server.serve(
        "/scripted", 200, "<svg xmlns=\"http://www.w3.org/2000/svg\"><script/></svg>".getBytes());
    server.serve("/huge", 200, new byte[8 * 1024 * 1024 + 1]);
    for (String path :
        new String[] {
          "/inward", "/plain", "/page", "/text", "/half", "/scripted", "/huge", "/gone"
        }) {
      var refused = client.error("add_image_from_url", url(server.url(path)));
      assertTrue(refused.startsWith("url:"), path + " -> " + refused);
    }
    assertEquals(0, stored());
  }

  @Test
  void needsThePermissionToEdit() throws Exception {
    reachTheTestServer();
    var refused = connect(author).error("add_image_from_url", url(server.url("/a.png")));
    assertTrue(refused.contains("posts:write"), refused);
    assertEquals(List.of(), server.requested);
  }

  @Test
  void downloadsNothingForAnAccountAtItsQuota() throws Exception {
    reachTheTestServer();
    try (var connection = database.getConnection();
        var insert =
            connection.prepareStatement(
                "INSERT INTO assets (id, owner_author_id, storage_key, mime_type, size_bytes)"
                    + " SELECT gen_random_uuid(), ?, 'minio/' || gen_random_uuid(), 'image/png', 1"
                    + " FROM generate_series(1, 300)")) {
      insert.setObject(1, author);
      insert.executeUpdate();
    }
    var refused = client.error("add_image_from_url", url(server.url("/a.png")));
    assertTrue(refused.contains("Storage limit reached"), refused);
    assertEquals(List.of(), server.requested);
  }

  @Test
  void countsAgainstTheUploadRateLimit() throws Exception {
    reachTheTestServer();
    for (int i = 0; i < 20; i++) {
      client.ok("add_image_from_url", url(server.url("/a.png")));
    }
    var refused = client.error("add_image_from_url", url(server.url("/a.png")));
    assertTrue(refused.startsWith("Too many requests"), refused);
    assertEquals(20, server.requested.size());
  }

  @Test
  void anAccountDownloadsTwoImagesAtATimeSoOthersAreNotHeldUp() throws Exception {
    reachTheTestServer();
    var started = new CountDownLatch(2);
    var release = new CountDownLatch(1);
    server.handle(
        "/held",
        exchange -> {
          started.countDown();
          try {
            release.await(10, TimeUnit.SECONDS);
          } catch (InterruptedException stopped) {
            return;
          }
          exchange.sendResponseHeaders(200, PNG.length);
          exchange.getResponseBody().write(PNG);
        });
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var held = new ArrayList<Future<JsonNode>>();
      try {
        for (int i = 0; i < 2; i++) {
          held.add(pool.submit(() -> client.ok("add_image_from_url", url(server.url("/held")))));
        }
        assertTrue(started.await(10, TimeUnit.SECONDS));
        var refused = client.error("add_image_from_url", url(server.url("/held")));
        assertTrue(refused.contains("still downloading"), refused);
        connect(world.reader(), "posts:write").ok("add_image_from_url", url(server.url("/a.png")));
      } finally {
        release.countDown();
      }
      for (var call : held) {
        call.get();
      }
    }
    client.ok("add_image_from_url", url(server.url("/a.png")));
  }

  private long stored() throws SQLException {
    return world.count("SELECT count(*) FROM assets WHERE owner_author_id = ?", author);
  }
}
