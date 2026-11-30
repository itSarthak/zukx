package com.zukx.features.publishing;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zukx.support.OwnerApi;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.List;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

@QuarkusTest
class SlugClaimIT {
  @TestHTTPResource URI base;
  @Inject AgroalDataSource database;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  @Test
  void onlyOnePostCanClaimTheSameSlug() throws Exception {
    UUID author = OwnerApi.author(database);
    UUID first = UUID.randomUUID();
    UUID second = UUID.randomUUID();
    try (var http = HttpClient.newHttpClient()) {
      for (var post : List.of(first, second)) {
        assertEquals(
            200,
            http.send(
                    request(author, "/posts", "POST", null, "{\"id\":\"" + post + "\"}"),
                    BodyHandlers.discarding())
                .statusCode());
        assertEquals(
            200,
            http.send(
                    request(
                        author,
                        "/posts/" + post + "/draft",
                        "PUT",
                        "1",
                        PublicationIT.document("Same Title", "")),
                    BodyHandlers.discarding())
                .statusCode());
      }
      var a =
          http.sendAsync(
              request(
                  author,
                  "/posts/" + first + "/publication",
                  "PUT",
                  "2",
                  "{\"slug\":\"same-title\"}"),
              BodyHandlers.discarding());
      var b =
          http.sendAsync(
              request(
                  author,
                  "/posts/" + second + "/publication",
                  "PUT",
                  "2",
                  "{\"slug\":\"same-title\"}"),
              BodyHandlers.discarding());
      assertEquals(
          List.of(200, 409),
          List.of(a.get().statusCode(), b.get().statusCode()).stream().sorted().toList());
      UUID winner = a.get().statusCode() == 200 ? first : second;
      UUID loser = winner.equals(first) ? second : first;
      assertEquals(
          200,
          http.send(
                  request(
                      author,
                      "/posts/" + winner + "/slug",
                      "PATCH",
                      "3",
                      "{\"slug\":\"updated-title\"}"),
                  BodyHandlers.discarding())
              .statusCode());
      assertEquals(
          409,
          http.send(
                  request(
                      author,
                      "/posts/" + loser + "/publication",
                      "PUT",
                      "2",
                      "{\"slug\":\"same-title\"}"),
                  BodyHandlers.discarding())
              .statusCode());
    }
  }

  private HttpRequest request(UUID author, String path, String method, String revision, String body)
      throws Exception {
    var request =
        OwnerApi.request(base, key, author, path).header("Content-Type", "application/json");
    if (revision != null) {
      request.header("If-Match", "\"revision-" + revision + "\"");
    }
    return request.method(method, BodyPublishers.ofString(body)).build();
  }
}
