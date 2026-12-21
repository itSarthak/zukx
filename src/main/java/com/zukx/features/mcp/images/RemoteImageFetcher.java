package com.zukx.features.mcp.images;

import com.zukx.features.mcp.McpToolFailure;
import com.zukx.features.media.ImageUploads;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import javax.net.ssl.SSLContext;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.io.SocketConfig;
import org.apache.hc.core5.util.Timeout;

/**
 * Downloads an https address an agent chose, without letting it reach anything that is not on the
 * public internet.
 *
 * <p>The client looks a name up through {@link #vetting}, and connects only to what that returns.
 * The check and the connection therefore use the same answer, so a name cannot change between them.
 * The request, SNI and certificate verification still use the name. Redirects are followed here,
 * one at a time, and each passes the same checks. Nothing is sent but the request line and headers:
 * no cookies, credentials or proxy.
 */
@ApplicationScoped
public class RemoteImageFetcher {
  private static final int MAX_REDIRECTS = 3;
  private static final int MAX_URL = 2_048;

  /** The system's name lookup, replaceable in tests. */
  interface Resolver {
    InetAddress[] resolve(String host) throws UnknownHostException;
  }

  private final Resolver resolver;
  private final Predicate<InetAddress> allowed;
  private final SSLContext tls;
  private final Duration connect;
  private final Duration read;
  private final Duration total;

  @Inject
  public RemoteImageFetcher() throws NoSuchAlgorithmException {
    this(
        InetAddress::getAllByName,
        PublicAddresses::isPublic,
        SSLContext.getDefault(),
        Duration.ofSeconds(5),
        Duration.ofSeconds(15),
        Duration.ofSeconds(30));
  }

  /** Test seam: {@code total} bounds the whole download, redirects included. */
  RemoteImageFetcher(
      Resolver resolver,
      Predicate<InetAddress> allowed,
      SSLContext tls,
      Duration connect,
      Duration read,
      Duration total) {
    this.resolver = resolver;
    this.allowed = allowed;
    this.tls = tls;
    this.connect = connect;
    this.read = read;
    this.total = total;
  }

  /** Writes at most {@link ImageUploads#MAX_BYTES} to {@code target}, or refuses. */
  void fetch(String url, Path target) {
    long deadline = System.nanoTime() + total.toNanos();
    URI address = checked(url);
    for (int redirects = 0; ; redirects++) {
      String location = get(address, target, deadline);
      if (location == null) {
        return;
      }
      if (redirects == MAX_REDIRECTS) {
        throw refused("url: the address redirects too many times. Give the image's final address.");
      }
      address = redirected(address, location);
    }
  }

  private static URI checked(String url) {
    if (url != null && url.length() <= MAX_URL) {
      try {
        var address = new URI(url.strip());
        if ("https".equalsIgnoreCase(address.getScheme())
            && address.getHost() != null
            && !address.getHost().contains("%")
            && address.getRawUserInfo() == null
            && !address.getRawAuthority().contains("@")) {
          return address;
        }
      } catch (URISyntaxException malformed) {
        // Refused below.
      }
    }
    throw refused("url: give a full https:// address with no user name or password in it.");
  }

  private static URI redirected(URI from, String location) {
    if (!location.isBlank()) {
      try {
        return checked(from.resolve(new URI(location)).toString());
      } catch (URISyntaxException malformed) {
        // Refused below.
      }
    }
    throw unreachable();
  }

  /** One request. Returns where it redirects to, or null once the file is written. */
  private String get(URI address, Path target, long deadline) {
    var connections =
        PoolingHttpClientConnectionManagerBuilder.create()
            .setDnsResolver(vetting())
            .setTlsSocketStrategy(
                ClientTlsStrategyBuilder.create().setSslContext(tls).buildClassic())
            .setDefaultSocketConfig(SocketConfig.custom().setSoTimeout(timeout(read)).build())
            .setDefaultConnectionConfig(
                ConnectionConfig.custom()
                    .setConnectTimeout(timeout(connect))
                    .setSocketTimeout(timeout(read))
                    .build())
            .build();
    var request = new HttpGet(address);
    request.setHeader("Accept", "image/png, image/jpeg, image/gif, image/svg+xml");
    // Cancelling closes the connection, which also ends a server that sends a byte at a time.
    var watchdog =
        CompletableFuture.runAsync(
            request::cancel,
            CompletableFuture.delayedExecutor(
                Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
    try (var client = client(connections)) {
      var response = client.executeOpen(null, request, null);
      try {
        String location = receive(response, request, target);
        // A cancelled read can look like the end of the file.
        if (location == null && request.isCancelled()) {
          throw unreachable();
        }
        return location;
      } finally {
        // Before closing, so that closing never reads the rest of an unwanted body.
        request.cancel();
        closeQuietly(response);
      }
    } catch (McpToolFailure refusal) {
      throw refusal;
    } catch (IOException | RuntimeException failure) {
      throw unreachable();
    } finally {
      watchdog.cancel(false);
    }
  }

  private static CloseableHttpClient client(
      org.apache.hc.client5.http.io.HttpClientConnectionManager connections) {
    return HttpClients.custom()
        .setConnectionManager(connections)
        .setUserAgent("ZUKX-image-fetch/1.0")
        .disableRedirectHandling()
        .disableAutomaticRetries()
        .disableContentCompression()
        .disableCookieManagement()
        .disableAuthCaching()
        .disableConnectionState()
        .build();
  }

  private static String receive(ClassicHttpResponse response, HttpGet request, Path target)
      throws IOException {
    int status = response.getCode();
    if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
      var location = response.getFirstHeader("Location");
      if (location == null) {
        throw unreachable();
      }
      return location.getValue();
    }
    var body = response.getEntity();
    if (status != 200 || body == null) {
      throw refused("url: the server did not return a file (HTTP " + status + ").");
    }
    if (body.getContentLength() > ImageUploads.MAX_BYTES) {
      throw tooLarge();
    }
    try (InputStream in = body.getContent();
        OutputStream out = Files.newOutputStream(target)) {
      var chunk = new byte[16 * 1024];
      long size = 0;
      for (int read = in.read(chunk); read >= 0; read = in.read(chunk)) {
        size += read;
        if (size > ImageUploads.MAX_BYTES) {
          request.cancel();
          throw tooLarge();
        }
        out.write(chunk, 0, read);
      }
    }
    return null;
  }

  private DnsResolver vetting() {
    return new DnsResolver() {
      @Override
      public InetAddress[] resolve(String host) throws UnknownHostException {
        InetAddress[] found = resolver.resolve(host);
        // Never return null: the client would then look the name up itself.
        if (found == null || found.length == 0 || !Arrays.stream(found).allMatch(allowed)) {
          throw new UnknownHostException("refused");
        }
        return found;
      }

      @Override
      public String resolveCanonicalHostname(String host) {
        return host;
      }
    };
  }

  private static Timeout timeout(Duration duration) {
    return Timeout.ofMilliseconds(duration.toMillis());
  }

  private static void closeQuietly(ClassicHttpResponse response) {
    try {
      response.close();
    } catch (IOException cancelled) {
      // The connection was cancelled on purpose.
    }
  }

  private static McpToolFailure refused(String message) {
    return new McpToolFailure("VALIDATION_FAILED", message);
  }

  private static McpToolFailure tooLarge() {
    return new McpToolFailure("TOO_LARGE", "url: the image is larger than 8 MB.");
  }

  /** One message for a name that does not exist and one that points inwards. */
  private static McpToolFailure unreachable() {
    return refused(
        "url: ZUKX could not download it. It only reaches public https addresses that answer"
            + " promptly.");
  }
}
