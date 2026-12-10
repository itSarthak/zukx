package com.zukx.features.engagement.live;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SupabaseSignalPublisherTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Signal SIGNAL =
      new Signal("notifications:u-1", Signal.INBOX_CHANGED, Map.of("notificationId", "n-1"));

  private HttpServer server;
  private final AtomicInteger status = new AtomicInteger(202);
  private final AtomicReference<String> retryAfter = new AtomicReference<>();
  private final AtomicReference<String> body = new AtomicReference<>();
  private final AtomicReference<com.sun.net.httpserver.Headers> headers = new AtomicReference<>();
  private final AtomicReference<String> path = new AtomicReference<>();
  private final AtomicInteger redirected = new AtomicInteger();

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/realtime/v1/api/broadcast",
        exchange -> {
          path.set(exchange.getRequestURI().getPath());
          headers.set(exchange.getRequestHeaders());
          body.set(new String(exchange.getRequestBody().readAllBytes()));
          if (retryAfter.get() != null) {
            exchange.getResponseHeaders().add("Retry-After", retryAfter.get());
          }
          if (status.get() == 302) {
            exchange.getResponseHeaders().add("Location", "http://127.0.0.1:1/elsewhere");
          }
          exchange.sendResponseHeaders(status.get(), -1);
          exchange.close();
        });
    server.createContext(
        "/elsewhere",
        exchange -> {
          redirected.incrementAndGet();
          exchange.sendResponseHeaders(200, -1);
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private SupabaseSignalPublisher publisher(String key) {
    return new SupabaseSignalPublisher(
        "http://127.0.0.1:" + server.getAddress().getPort(), key, Duration.ofSeconds(2), JSON);
  }

  @Test
  void sendsOneRequestWithEveryMessageMarkedPrivate() throws Exception {
    var second = new Signal("notifications:u-2", Signal.ACTIVITY_LIKE, Map.of("count", "3"));
    publisher("sb_secret_abc").send(List.of(SIGNAL, second));

    assertEquals("/realtime/v1/api/broadcast", path.get());
    JsonNode sent = JSON.readTree(body.get());
    assertEquals(2, sent.path("messages").size());
    assertEquals("notifications:u-1", sent.at("/messages/0/topic").asText());
    assertEquals("inbox_changed", sent.at("/messages/0/event").asText());
    assertTrue(sent.at("/messages/0/private").asBoolean());
    assertEquals("n-1", sent.at("/messages/0/payload/notificationId").asText());
    assertEquals("3", sent.at("/messages/1/payload/count").asText());
  }

  @Test
  void aNewStyleSecretKeyTravelsInTheApikeyHeaderOnly() throws Exception {
    publisher("sb_secret_abc").send(List.of(SIGNAL));
    assertEquals("sb_secret_abc", headers.get().getFirst("apikey"));
    assertNull(headers.get().getFirst("Authorization"));
  }

  @Test
  void aLegacyJwtKeyAlsoGoesInTheAuthorizationHeader() throws Exception {
    publisher("eyJ.legacy.key").send(List.of(SIGNAL));
    assertEquals("eyJ.legacy.key", headers.get().getFirst("apikey"));
    assertEquals("Bearer eyJ.legacy.key", headers.get().getFirst("Authorization"));
  }

  @Test
  void sendsNothingForAnEmptyBatch() throws Exception {
    publisher("sb_secret_abc").send(List.of());
    assertNull(body.get());
  }

  @Test
  void aRejectionCarriesACoarseCodeAndRetryAfter() {
    status.set(429);
    retryAfter.set("7");
    var failure =
        assertThrows(
            SignalSendException.class, () -> publisher("sb_secret_abc").send(List.of(SIGNAL)));
    assertEquals("http_429", failure.code());
    assertEquals(Duration.ofSeconds(7), failure.retryAfter());
  }

  @Test
  void neverFollowsARedirect() {
    status.set(302);
    var failure =
        assertThrows(
            SignalSendException.class, () -> publisher("sb_secret_abc").send(List.of(SIGNAL)));
    assertEquals("redirect", failure.code());
    assertEquals(0, redirected.get(), "The key must not be sent to the redirect target");
  }

  @Test
  void anUnreachableHostIsACoarseNetworkOrTimeoutCode() {
    server.stop(0);
    var failure =
        assertThrows(
            SignalSendException.class, () -> publisher("sb_secret_abc").send(List.of(SIGNAL)));
    assertTrue(List.of("network", "timeout").contains(failure.code()), failure.code());
    assertFalse(failure.getMessage().contains("127.0.0.1"), "No address in the message");
    assertFalse(failure.getMessage().contains("sb_secret"), "No key in the message");
  }

  @Test
  void acceptsOnlyAPlainHttpsOriginOrALocalGateway() {
    assertDoesNotThrow(() -> SupabaseSignalPublisher.validateUrl("https://abc.supabase.co"));
    assertDoesNotThrow(() -> SupabaseSignalPublisher.validateUrl("https://abc.supabase.co/"));
    assertDoesNotThrow(() -> SupabaseSignalPublisher.validateUrl("http://localhost:54321"));
    assertDoesNotThrow(() -> SupabaseSignalPublisher.validateUrl("http://127.0.0.1:54321"));
    for (String bad :
        List.of(
            "http://abc.supabase.co",
            "https://abc.supabase.co/realtime",
            "https://user:pw@abc.supabase.co",
            "https://abc.supabase.co?x=1",
            "https://abc.supabase.co#frag",
            "ftp://abc.supabase.co",
            "abc.supabase.co",
            "")) {
      assertThrows(
          IllegalArgumentException.class, () -> SupabaseSignalPublisher.validateUrl(bad), bad);
    }
  }

  @Test
  void aKeyIsRequired() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new SupabaseSignalPublisher(
                "https://abc.supabase.co", " ", Duration.ofSeconds(1), JSON));
  }
}
