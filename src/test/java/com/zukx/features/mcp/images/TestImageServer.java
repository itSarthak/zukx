package com.zukx.features.mcp.images;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/**
 * A real HTTPS server on the loopback interface, standing in for the internet. Its certificate
 * names {@code images.test} only, and {@link #fetcher()} is the one client allowed to treat its
 * loopback address as public. Every other address is judged by the real rules.
 */
final class TestImageServer implements AutoCloseable {
  static final byte[] PNG =
      Base64.getDecoder()
          .decode(
              "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZkAAAAASUVORK5CYII=");
  private static final char[] PASSWORD = "test-only".toCharArray();
  private static SSLContext tls;

  final List<String> requested = new CopyOnWriteArrayList<>();
  final Map<String, List<InetAddress>> names = new ConcurrentHashMap<>();
  private final HttpsServer server;
  private final InetAddress loopback = InetAddress.getByName("127.0.0.1");

  TestImageServer() throws Exception {
    server = HttpsServer.create(new InetSocketAddress(loopback, 0), 0);
    server.setHttpsConfigurator(new HttpsConfigurator(tls()));
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.start();
    names.put("images.test", List.of(loopback));
    names.put("other.test", List.of(loopback));
  }

  String url(String path) {
    return url("images.test", path);
  }

  String url(String host, String path) {
    return "https://" + host + ":" + server.getAddress().getPort() + path;
  }

  void serve(String path, int status, byte[] body, String... headers) {
    handle(
        path,
        exchange -> {
          for (int i = 0; i < headers.length; i += 2) {
            exchange.getResponseHeaders().add(headers[i], headers[i + 1]);
          }
          exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
          exchange.getResponseBody().write(body);
        });
  }

  void redirect(String path, String location) {
    serve(path, 302, new byte[0], "Location", location);
  }

  void handle(String path, HttpHandler handler) {
    server.createContext(
        path,
        exchange -> {
          requested.add(exchange.getRequestURI().getPath());
          try (exchange) {
            handler.handle(exchange);
          } catch (IOException gone) {
            // The client stopped reading, which some tests expect.
          }
        });
  }

  RemoteImageFetcher fetcher() throws Exception {
    return fetcher(Duration.ofSeconds(10));
  }

  RemoteImageFetcher fetcher(Duration total) throws Exception {
    return new RemoteImageFetcher(
        this::resolve,
        address -> address.equals(loopback) || PublicAddresses.isPublic(address),
        tls(),
        Duration.ofSeconds(5),
        Duration.ofSeconds(5),
        total);
  }

  /** The client side of the test certificate. */
  SSLContext fetcherTls() throws Exception {
    return tls();
  }

  InetAddress[] resolve(String host) throws UnknownHostException {
    var known = names.get(host);
    if (known != null) {
      return known.toArray(InetAddress[]::new);
    }
    // Literal addresses parse without a lookup; no other name exists here.
    if (host.matches("[0-9.]+|\\[?[0-9a-fA-F:.]*:[0-9a-fA-F:.]*\\]?|localhost")) {
      return InetAddress.getAllByName(host);
    }
    throw new UnknownHostException(host);
  }

  static String exchangeHost(HttpExchange exchange) {
    return exchange.getRequestHeaders().getFirst("Host");
  }

  @Override
  public void close() {
    server.stop(0);
  }

  /** A certificate made for this run, so no private key is kept in the repository. */
  private static synchronized SSLContext tls() throws Exception {
    if (tls == null) {
      Path directory = Files.createTempDirectory("zukx-tls");
      Path keystore = directory.resolve("test.p12");
      var keytool =
          new ProcessBuilder(
                  Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                  "-genkeypair",
                  "-alias",
                  "test",
                  "-keyalg",
                  "EC",
                  "-groupname",
                  "secp256r1",
                  "-dname",
                  "CN=images.test",
                  "-ext",
                  "SAN=dns:images.test",
                  "-validity",
                  "2",
                  "-storetype",
                  "PKCS12",
                  "-keystore",
                  keystore.toString(),
                  "-storepass",
                  new String(PASSWORD))
              .inheritIO()
              .start();
      if (keytool.waitFor() != 0) {
        throw new IllegalStateException("keytool failed");
      }
      var store = KeyStore.getInstance("PKCS12");
      try (var input = Files.newInputStream(keystore)) {
        store.load(input, PASSWORD);
      }
      Files.delete(keystore);
      Files.delete(directory);
      var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
      keys.init(store, PASSWORD);
      var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      trust.init(store);
      var context = SSLContext.getInstance("TLS");
      context.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
      tls = context;
    }
    return tls;
  }
}
