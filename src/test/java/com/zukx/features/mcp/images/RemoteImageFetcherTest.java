package com.zukx.features.mcp.images;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zukx.features.mcp.McpToolFailure;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The server downloading an address an agent chose is the classic way into a private network, so
 * every refusal here is checked against a server that would have answered.
 */
class RemoteImageFetcherTest {
  private static final int MAX = 8 * 1024 * 1024;

  @TempDir Path directory;
  TestImageServer server;

  @BeforeEach
  void start() throws Exception {
    server = new TestImageServer();
    server.serve("/a.png", 200, TestImageServer.PNG, "Content-Type", "image/png");
  }

  @AfterEach
  void stop() {
    server.close();
  }

  @Test
  void downloadsFromAPublicHttpsAddressUnderItsOwnName() throws Exception {
    var host = new StringBuilder();
    server.handle(
        "/host",
        exchange -> {
          host.append(TestImageServer.exchangeHost(exchange));
          exchange.sendResponseHeaders(200, 3);
          exchange.getResponseBody().write(new byte[] {1, 2, 3});
        });
    assertArrayEquals(TestImageServer.PNG, fetch(server.url("/a.png")));
    assertArrayEquals(new byte[] {1, 2, 3}, fetch(server.url("/host")));
    // The connection went to the vetted address; the request still names the host.
    assertTrue(server.url("/host").startsWith("https://" + host + "/"), host.toString());
  }

  @Test
  void refusesAnythingButAPlainHttpsAddress() {
    for (String url :
        new String[] {
          server.url("/a.png").replace("https://", "http://"),
          "ftp://images.test/a.png",
          "file:///etc/passwd",
          "//images.test/a.png",
          "/a.png",
          "https:///a.png",
          "https:a.png",
          server.url("user@images.test", "/a.png"),
          server.url("user:secret@images.test", "/a.png"),
          server.url("images.test%00.example", "/a.png"),
          "https://images.test\\@127.0.0.1/a.png",
          "not a url",
          "",
          "https://images.test/" + "a".repeat(3000)
        }) {
      refused(url);
    }
    assertEquals(List.of(), server.requested);
  }

  @Test
  void refusesLiteralAndNamedInternalAddresses() throws Exception {
    server.names.put("metadata.test", List.of(address("169.254.169.254")));
    server.names.put("private.test", List.of(address("10.1.2.3")));
    server.names.put("shared.test", List.of(address("100.64.0.1")));
    server.names.put("six.test", List.of(address("fd00::1")));
    server.names.put("nothing.test", List.of());
    // One public address does not excuse an internal one beside it.
    server.names.put("mixed.test", List.of(address("127.0.0.1"), address("192.168.1.1")));
    var strict = strict();
    try (var listener = new Listener("127.0.0.1")) {
      server.names.put("inward.test", List.of(address("127.0.0.1")));
      refused(strict, "https://inward.test:" + listener.port() + "/a.png");
      refused(strict, "https://mixed.test:" + listener.port() + "/a.png");
      assertEquals(0, listener.connections());
    }
    for (String url :
        new String[] {
          "https://metadata.test/",
          "https://private.test/",
          "https://shared.test/",
          "https://six.test/",
          "https://nothing.test/",
          "https://unknown.test/",
          "https://169.254.169.254/latest/meta-data/",
          "https://10.0.0.1/",
          "https://192.168.0.1/",
          "https://[::1]/",
          "https://[fe80::1]/",
          "https://[::ffff:10.0.0.1]/",
          "https://0.0.0.0/"
        }) {
      refused(strict, url);
    }
  }

  @Test
  void neverOpensAConnectionToTheLoopbackInterfaceUnderTheRealRules() throws Exception {
    var real =
        new RemoteImageFetcher(
            InetAddress::getAllByName,
            PublicAddresses::isPublic,
            server.fetcherTls(),
            Duration.ofSeconds(2),
            Duration.ofSeconds(2),
            Duration.ofSeconds(5));
    try (var four = new Listener("127.0.0.1");
        var six = new Listener("::1")) {
      // Spellings of the loopback interface, some of which the URL parser already rejects.
      for (String host :
          new String[] {
            "127.0.0.1",
            "localhost",
            "127.1",
            "2130706433",
            "[::ffff:127.0.0.1]",
            "127.0.0.1.",
            "0.0.0.0"
          }) {
        assertEquals(
            "VALIDATION_FAILED",
            refused(real, "https://" + host + ":" + four.port() + "/a.png").code(),
            host);
      }
      for (String host : new String[] {"[::1]", "[::]", "[0:0:0:0:0:0:0:1]"}) {
        refused(real, "https://" + host + ":" + six.port() + "/a.png");
      }
      assertEquals(0, four.connections());
      assertEquals(0, six.connections());

      // The listener does see a client that is allowed through.
      var lax =
          new RemoteImageFetcher(
              InetAddress::getAllByName,
              address -> true,
              server.fetcherTls(),
              Duration.ofSeconds(2),
              Duration.ofSeconds(2),
              Duration.ofSeconds(5));
      refused(lax, "https://127.0.0.1:" + four.port() + "/a.png");
      assertEquals(1, four.connections());
    }
  }

  @Test
  void looksTheNameUpOncePerConnectionSoItCannotChangeAfterTheCheck() throws Exception {
    var lookups = new AtomicInteger();
    var fetcher =
        new RemoteImageFetcher(
            host -> {
              // A rebinding name: public the first time, internal ever after.
              lookups.incrementAndGet();
              return new InetAddress[] {address(lookups.get() == 1 ? "127.0.0.1" : "10.0.0.1")};
            },
            address -> address.getHostAddress().equals("127.0.0.1"),
            server.fetcherTls(),
            Duration.ofSeconds(5),
            Duration.ofSeconds(5),
            Duration.ofSeconds(10));
    fetcher.fetch(server.url("/a.png"), directory.resolve("once"));
    assertEquals(1, lookups.get());
  }

  @Test
  void checksTheCertificateAgainstTheNameInTheAddress() {
    refused(server.url("other.test", "/a.png"));
    assertEquals(List.of(), server.requested);
  }

  @Test
  void followsRedirectsButChecksEachOne() throws Exception {
    server.redirect("/relative", "/a.png");
    server.redirect("/absolute", server.url("/relative"));
    server.redirect("/third", "/absolute");
    assertArrayEquals(TestImageServer.PNG, fetch(server.url("/third")));
    server.redirect("/fourth", "/third");
    refused(server.url("/fourth"));
  }

  @Test
  void refusesARedirectToAnInternalOrInsecureAddress() throws Exception {
    // ::1 stands for the private network: the test client may only treat 127.0.0.1 as public.
    try (var internal = new Listener("::1")) {
      server.names.put("internal.test", List.of(address("::1")));
      server.redirect("/to-private", "https://internal.test:" + internal.port() + "/a.png");
      server.redirect("/to-literal", "https://[::1]:" + internal.port() + "/a.png");
      server.redirect("/to-metadata", "https://169.254.169.254/latest/meta-data/");
      server.redirect("/to-http", server.url("/a.png").replace("https://", "http://"));
      server.redirect("/to-userinfo", server.url("a@images.test", "/a.png"));
      server.redirect("/to-nothing", " ");
      server.serve("/no-location", 302, new byte[0]);
      for (String path :
          new String[] {
            "/to-private",
            "/to-literal",
            "/to-metadata",
            "/to-http",
            "/to-userinfo",
            "/to-nothing",
            "/no-location"
          }) {
        refused(server.url(path));
      }
      assertEquals(0, internal.connections());
    }
    assertTrue(!server.requested.contains("/a.png"), server.requested.toString());
  }

  @Test
  void stopsAtEightMegabytesWhateverTheServerSays() throws Exception {
    server.serve("/exact", 200, new byte[MAX]);
    assertEquals(MAX, fetch(server.url("/exact")).length);

    server.serve("/declared", 200, new byte[MAX + 1]);
    assertEquals("TOO_LARGE", refused(server.url("/declared")).code());

    // No Content-Length, and no end.
    var sent = new AtomicInteger();
    server.handle(
        "/endless",
        exchange -> {
          exchange.sendResponseHeaders(200, 0);
          byte[] chunk = new byte[64 * 1024];
          while (sent.get() < 1024) {
            exchange.getResponseBody().write(chunk);
            sent.incrementAndGet();
          }
        });
    assertEquals("TOO_LARGE", refused(server.url("/endless")).code());
    assertTrue(sent.get() < 1024, "the download was not cut off");
  }

  @Test
  void givesUpOnAServerThatTrickles() throws Exception {
    server.handle(
        "/trickle",
        exchange -> {
          exchange.sendResponseHeaders(200, 0);
          for (int i = 0; i < 100; i++) {
            exchange.getResponseBody().write(1);
            exchange.getResponseBody().flush();
            try {
              Thread.sleep(200);
            } catch (InterruptedException stopped) {
              return;
            }
          }
        });
    var quick = server.fetcher(Duration.ofSeconds(2));
    long started = System.nanoTime();
    refused(quick, server.url("/trickle"));
    assertTrue(Duration.ofNanos(System.nanoTime() - started).toSeconds() < 10);
  }

  @Test
  void refusesAnyAnswerThatIsNotTheFile() {
    server.serve("/missing", 404, "no".getBytes());
    server.serve("/broken", 500, new byte[0]);
    server.serve("/partial", 206, TestImageServer.PNG);
    for (String path : new String[] {"/missing", "/broken", "/partial"}) {
      refused(server.url(path));
    }
  }

  private byte[] fetch(String url) throws Exception {
    Path target = directory.resolve("download");
    server.fetcher().fetch(url, target);
    return Files.readAllBytes(target);
  }

  /** The test server's client, without the exception that makes loopback public. */
  private RemoteImageFetcher strict() throws Exception {
    return new RemoteImageFetcher(
        server::resolve,
        PublicAddresses::isPublic,
        server.fetcherTls(),
        Duration.ofSeconds(2),
        Duration.ofSeconds(2),
        Duration.ofSeconds(5));
  }

  private McpToolFailure refused(String url) {
    try {
      return refused(server.fetcher(), url);
    } catch (Exception failure) {
      throw new AssertionError(failure);
    }
  }

  private McpToolFailure refused(RemoteImageFetcher fetcher, String url) {
    return assertThrows(
        McpToolFailure.class, () -> fetcher.fetch(url, directory.resolve("refused")), url);
  }

  private static InetAddress address(String literal) {
    try {
      return InetAddress.getByName(literal);
    } catch (java.net.UnknownHostException impossible) {
      throw new AssertionError(impossible);
    }
  }
}
