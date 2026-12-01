package com.zukx.features.posts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zukx.support.OwnerApi;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

@QuarkusTest
class PostsIT {
  @TestHTTPResource URI base;
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  @Test
  void concurrentCreationReturnsOneBlankDraftAndScopesListAndDetailToItsOwner() throws Exception {
    UUID owner = OwnerApi.author(database);
    UUID other = OwnerApi.author(database);
    UUID id = UUID.randomUUID();
    try (var http = HttpClient.newHttpClient()) {
      var create =
          OwnerApi.request(base, key, owner, "/posts")
              .header("Content-Type", "application/json")
              .POST(BodyPublishers.ofString("{\"id\":\"" + id + "\"}"))
              .build();
      var first = http.sendAsync(create, BodyHandlers.ofString());
      var second = http.sendAsync(create, BodyHandlers.ofString());
      var draft = json.readTree(first.get().body());
      assertEquals(id.toString(), draft.path("id").asText());
      assertEquals(draft, json.readTree(second.get().body()));
      assertEquals("", draft.path("title").asText());
      assertEquals(1, draft.path("blocks").size());
      assertEquals("text", draft.path("blocks").get(0).path("type").asText());
      assertEquals("\"revision-1\"", first.get().headers().firstValue("etag").orElseThrow());
      String path = "/posts/" + id;
      var response =
          http.send(
              OwnerApi.request(base, key, owner, path).GET().build(), BodyHandlers.ofString());
      assertEquals("\"revision-1\"", response.headers().firstValue("etag").orElseThrow());
      var detail = (ObjectNode) json.readTree(response.body());
      assertTrue(detail.remove("publication").isNull());
      assertFalse(detail.remove("pendingReaderChanges").booleanValue());
      assertEquals(draft, detail);
      assertEquals(
          404,
          http.send(
                  OwnerApi.request(base, key, other, path).GET().build(), BodyHandlers.discarding())
              .statusCode());
      assertEquals(
          404,
          http.send(
                  OwnerApi.request(base, key, other, "/posts")
                      .header("Content-Type", "application/json")
                      .POST(BodyPublishers.ofString("{\"id\":\"" + id + "\"}"))
                      .build(),
                  BodyHandlers.discarding())
              .statusCode());
      var list =
          http.send(
              OwnerApi.request(base, key, owner, "/posts").GET().build(), BodyHandlers.ofString());
      assertEquals(
          id.toString(), json.readTree(list.body()).path("posts").get(0).path("id").asText());
      var foreign =
          http.send(
              OwnerApi.request(base, key, other, "/posts").GET().build(), BodyHandlers.ofString());
      assertEquals(0, json.readTree(foreign.body()).path("posts").size());
    }
  }
}
