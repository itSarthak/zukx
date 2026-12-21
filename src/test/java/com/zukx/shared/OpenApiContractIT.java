package com.zukx.shared;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

@QuarkusTest
class OpenApiContractIT {
  @TestHTTPResource URI base;
  @Inject ObjectMapper json;

  @Test
  void exposesAllAuthorOnboardingPublishingReaderAndMediaPathsInOpenApi() throws Exception {
    try (var http = HttpClient.newHttpClient()) {
      var response =
          http.send(
              HttpRequest.newBuilder(base.resolve("/q/openapi?format=json")).GET().build(),
              BodyHandlers.ofString());
      assertEquals(200, response.statusCode());
      JsonNode paths = json.readTree(response.body()).path("paths");

      Map<String, List<String>> expected =
          Map.ofEntries(
              Map.entry("/api/v1/internal/auth/google/start", List.of("post")),
              Map.entry("/api/v1/internal/auth/google/complete", List.of("post")),
              Map.entry("/api/v1/me", List.of("get")),
              Map.entry("/api/v1/me/onboarding", List.of("patch")),
              Map.entry("/api/v1/me/onboarding/sample-complete", List.of("post")),
              Map.entry("/api/v1/me/handle", List.of("get", "post")),
              Map.entry("/api/v1/me/profile", List.of("patch")),
              Map.entry("/api/v1/me/visibility", List.of("patch")),
              Map.entry("/api/v1/me/posts", List.of("get", "post")),
              Map.entry("/api/v1/me/posts/{id}", List.of("get", "delete")),
              Map.entry("/api/v1/me/posts/{postId}/draft", List.of("patch", "put")),
              Map.entry("/api/v1/me/posts/{postId}/publication", List.of("get", "put", "delete")),
              Map.entry("/api/v1/me/posts/{postId}/slug", List.of("patch")),
              Map.entry("/api/v1/me/posts/{id}/archive", List.of("post")),
              Map.entry("/api/v1/me/posts/{id}/restore", List.of("post")),
              Map.entry("/api/v1/me/posts/{id}/featured-position", List.of("put")),
              Map.entry("/api/v1/me/wall-preview", List.of("get")),
              Map.entry("/api/v1/me/access-tokens", List.of("get", "post")),
              Map.entry("/api/v1/me/access-tokens/{id}", List.of("delete")),
              Map.entry("/api/v1/me/assets", List.of("post")),
              Map.entry("/api/v1/me/assets/{id}/content", List.of("get")),
              Map.entry("/api/v1/reader/authors/{handle}", List.of("get")),
              Map.entry("/api/v1/reader/authors/{handle}/posts/{slug}", List.of("get")),
              Map.entry("/api/v1/reader/media/{id}/content", List.of("get")));

      for (var entry : expected.entrySet()) {
        JsonNode pathItem = paths.get(entry.getKey());
        assertTrue(pathItem != null, "Missing OpenAPI path: " + entry.getKey());
        for (String method : entry.getValue()) {
          assertTrue(
              pathItem.has(method), "Missing OpenAPI method " + method + " on " + entry.getKey());
        }
      }
    }
  }
}
