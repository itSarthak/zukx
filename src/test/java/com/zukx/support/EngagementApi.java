package com.zukx.support;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.util.UUID;

/** Builds requests the way the Next.js BFF does: a signed service assertion, optional subject. */
public final class EngagementApi {
  private EngagementApi() {}

  public static HttpRequest.Builder request(URI base, String key, UUID account, String path)
      throws Exception {
    String subject = account == null ? null : account.toString();
    return HttpRequest.newBuilder(base.resolve("/api/v1" + path))
        .header(
            "Authorization",
            "Bearer " + AuthorPublishingFixtures.serviceAssertion(key, "zukx-backend", subject));
  }

  /** A request from a guest (no account) or a signed-in reader who also carries a visitor id. */
  public static HttpRequest visit(
      URI base, String key, UUID account, UUID visitor, String method, String path, String body)
      throws Exception {
    return visit(base, key, account, visitor, "", method, path, body);
  }

  /** As above, with extra signed claims such as the cookie-less fingerprint. */
  public static HttpRequest visit(
      URI base,
      String key,
      UUID account,
      UUID visitor,
      String extraClaims,
      String method,
      String path,
      String body)
      throws Exception {
    String token =
        AuthorPublishingFixtures.serviceAssertion(
            key,
            "zukx-backend",
            account == null ? null : account.toString(),
            visitor == null ? null : visitor.toString(),
            extraClaims);
    return HttpRequest.newBuilder(base.resolve("/api/v1" + path))
        .header("Authorization", "Bearer " + token)
        .header("Content-Type", "application/json")
        .method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body))
        .build();
  }

  public static HttpRequest get(URI base, String key, UUID account, String path) throws Exception {
    return request(base, key, account, path).GET().build();
  }

  public static HttpRequest send(
      URI base, String key, UUID account, String method, String path, String body)
      throws Exception {
    var builder = request(base, key, account, path).header("Content-Type", "application/json");
    return builder
        .method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body))
        .build();
  }

  public static HttpRequest unsigned(URI base, String method, String path) {
    return HttpRequest.newBuilder(base.resolve("/api/v1" + path))
        .method(method, BodyPublishers.noBody())
        .build();
  }

  public static String comment(UUID id, UUID parent, String body) {
    return "{\"id\":\""
        + id
        + "\""
        + (parent == null ? "" : ",\"parentId\":\"" + parent + "\"")
        + ",\"body\":"
        + quote(body)
        + "}";
  }

  private static String quote(String value) {
    var out = new StringBuilder("\"");
    for (char c : value.toCharArray()) {
      switch (c) {
        case '\\' -> out.append("\\\\");
        case '"' -> out.append("\\\"");
        case '\n' -> out.append("\\n");
        case '\t' -> out.append("\\t");
        case '\r' -> out.append("\\r");
        default -> out.append(c);
      }
    }
    return out.append('"').toString();
  }
}
