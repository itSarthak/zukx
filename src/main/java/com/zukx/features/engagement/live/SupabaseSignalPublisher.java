package com.zukx.features.engagement.live;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Publishes private Broadcast messages through the Supabase Realtime HTTP endpoint, many in one
 * request. One shared client keeps the TLS connection alive, which matters on a small CPU.
 */
public final class SupabaseSignalPublisher implements SignalPublisher {
  private static final Set<String> LOCAL_HOSTS =
      Set.of("localhost", "127.0.0.1", "::1", "host.docker.internal", "supabase-gateway");

  private final URI endpoint;
  private final String key;
  private final Duration timeout;
  private final HttpClient http;
  private final ObjectMapper json;

  public SupabaseSignalPublisher(String baseUrl, String key, Duration timeout, ObjectMapper json) {
    validateUrl(baseUrl);
    if (key == null || key.isBlank()) {
      throw new IllegalArgumentException("The Supabase publisher key is required");
    }
    this.endpoint = URI.create(baseUrl.replaceAll("/+$", "") + "/realtime/v1/api/broadcast");
    this.key = key;
    this.timeout = timeout;
    this.json = json;
    // Never follow a redirect: the key must not leave the configured origin.
    this.http =
        HttpClient.newBuilder()
            .connectTimeout(timeout)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
  }

  /**
   * Accepts only a bare project origin over HTTPS. Plain HTTP is allowed for a local gateway, so
   * the key never travels in cleartext to a real host.
   */
  public static void validateUrl(String raw) {
    URI uri;
    try {
      uri = URI.create(raw == null ? "" : raw.strip());
    } catch (IllegalArgumentException malformed) {
      throw bad();
    }
    boolean plainOrigin =
        uri.getHost() != null
            && uri.getUserInfo() == null
            && uri.getRawQuery() == null
            && uri.getRawFragment() == null
            && (uri.getRawPath() == null
                || uri.getRawPath().isEmpty()
                || uri.getRawPath().equals("/"));
    if (!plainOrigin) {
      throw bad();
    }
    String scheme = uri.getScheme() == null ? "" : uri.getScheme();
    if (scheme.equals("https")) {
      return;
    }
    if (scheme.equals("http") && LOCAL_HOSTS.contains(uri.getHost().replaceAll("[\\[\\]]", ""))) {
      return;
    }
    throw new IllegalArgumentException("SUPABASE_URL must use https except for a local gateway");
  }

  private static IllegalArgumentException bad() {
    return new IllegalArgumentException(
        "SUPABASE_URL must be a plain origin such as https://<project>.supabase.co");
  }

  @Override
  public void send(List<Signal> signals) throws SignalSendException {
    if (signals.isEmpty()) {
      return;
    }
    byte[] body;
    try {
      var messages = new java.util.ArrayList<Map<String, Object>>(signals.size());
      for (Signal signal : signals) {
        var message = new LinkedHashMap<String, Object>();
        message.put("topic", signal.topic());
        message.put("event", signal.event());
        message.put("private", true);
        message.put("payload", signal.payload());
        messages.add(message);
      }
      body = json.writeValueAsBytes(Map.of("messages", messages));
    } catch (JsonProcessingException failure) {
      throw new SignalSendException("encode");
    }
    var request =
        HttpRequest.newBuilder(endpoint)
            .timeout(timeout)
            .header("Content-Type", "application/json")
            .header("apikey", key)
            .POST(HttpRequest.BodyPublishers.ofByteArray(body));
    // The new sb_secret_ keys are not JWTs and belong in apikey alone; a legacy JWT key also
    // goes in the Authorization header.
    if (!key.startsWith("sb_secret_") && !key.startsWith("sb_publishable_")) {
      request.header("Authorization", "Bearer " + key);
    }
    HttpResponse<Void> response;
    try {
      response = http.send(request.build(), HttpResponse.BodyHandlers.discarding());
    } catch (HttpTimeoutException timedOut) {
      throw new SignalSendException("timeout");
    } catch (IOException failure) {
      // The message can echo the URL, so only a coarse code leaves this method.
      throw new SignalSendException("network");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new SignalSendException("interrupted");
    }
    int status = response.statusCode();
    if (status >= 200 && status < 300) {
      return;
    }
    String code = status >= 300 && status < 400 ? "redirect" : "http_" + status;
    throw new SignalSendException(
        code, retryAfter(response.headers().firstValue("Retry-After").orElse("")));
  }

  private static Duration retryAfter(String value) {
    try {
      long seconds = Long.parseLong(value.strip());
      return seconds < 0 ? Duration.ZERO : Duration.ofSeconds(Math.min(seconds, 3600));
    } catch (NumberFormatException notSeconds) {
      return Duration.ZERO;
    }
  }
}
