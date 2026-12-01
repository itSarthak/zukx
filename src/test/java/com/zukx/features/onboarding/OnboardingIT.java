package com.zukx.features.onboarding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.support.AuthorPublishingFixtures;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

@QuarkusTest
class OnboardingIT {
  @TestHTTPResource URI base;
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  @Test
  void savesDetailsAndOptionalUseCasesAndCompletesTheSample() throws Exception {
    UUID id = seedAuthor();
    try (var client = HttpClient.newHttpClient()) {
      assertEquals(
          422,
          send(client, id, "PATCH", "/onboarding", "{\"step\":1,\"firstName\":\"\"}").statusCode());
      var details =
          send(
              client,
              id,
              "PATCH",
              "/onboarding",
              """
              {"step":1,"firstName":" Mira ","lastName":"","referralSource":"A friend"}
              """);
      assertEquals(200, details.statusCode());
      assertEquals(2, body(details).path("setupStep").intValue());
      var resumed = body(send(client, id, "GET", "", null));
      assertEquals("Mira", resumed.path("firstName").asText());
      assertTrue(resumed.path("email").asText().endsWith("@example.test"));

      assertEquals(
          422,
          send(client, id, "PATCH", "/onboarding", "{\"step\":2,\"intendedUseCodes\":[1,1]}")
              .statusCode());
      assertEquals(
          200,
          send(client, id, "PATCH", "/onboarding", "{\"step\":2,\"intendedUseCodes\":[1,4]}")
              .statusCode());
      assertEquals(
          0,
          body(send(client, id, "PATCH", "/onboarding", "{\"step\":2,\"intendedUseCodes\":[]}"))
              .path("intendedUseCodes")
              .size());
      String handle = "mira-" + id.toString().substring(0, 8);
      assertEquals(422, send(client, id, "GET", "/handle?handle=ab", null).statusCode());
      var beforeClaim = body(send(client, id, "GET", "/handle?handle=" + handle, null));
      assertTrue(beforeClaim.path("available").asBoolean());
      var claimed = body(send(client, id, "POST", "/handle", "{\"handle\":\"" + handle + "\"}"));
      assertEquals(handle, claimed.path("handle").asText());
      UUID other = seedAuthor();
      var taken = body(send(client, other, "GET", "/handle?handle=" + handle, null));
      assertEquals(false, taken.path("available").asBoolean());
      assertEquals(4, claimed.path("setupStep").intValue());
      var completed = body(send(client, id, "POST", "/onboarding/sample-complete", "{}"));
      assertTrue(completed.path("sampleCompleted").asBoolean());
      assertEquals(5, completed.path("setupStep").intValue());
      assertEquals(200, send(client, id, "POST", "/onboarding/sample-complete", "{}").statusCode());
    }
  }

  @Test
  void serializesCompetingNormalizedHandleClaimsAndPermitsSameAuthorRetry() throws Exception {
    UUID first = seedAuthor();
    UUID second = seedAuthor();
    String handle = "race-" + first.toString().substring(0, 8);
    try (var client = HttpClient.newHttpClient()) {
      for (UUID id : List.of(first, second)) {
        assertEquals(
            200,
            send(
                    client,
                    id,
                    "PATCH",
                    "/onboarding",
                    "{\"step\":1,\"firstName\":\"Mira\",\"referralSource\":\"Friend\"}")
                .statusCode());
        assertEquals(
            200,
            send(client, id, "PATCH", "/onboarding", "{\"step\":2,\"intendedUseCodes\":[]}")
                .statusCode());
      }
      var a =
          client.sendAsync(
              request(first, "POST", "/handle", "{\"handle\":\"" + handle + "\"}"),
              HttpResponse.BodyHandlers.ofString());
      var b =
          client.sendAsync(
              request(
                  second,
                  "POST",
                  "/handle",
                  "{\"handle\":\"" + handle.toUpperCase(java.util.Locale.ROOT) + "\"}"),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(
          List.of(200, 409),
          List.of(a.get().statusCode(), b.get().statusCode()).stream().sorted().toList());
      UUID winner = a.get().statusCode() == 200 ? first : second;
      assertEquals(
          200,
          send(client, winner, "POST", "/handle", "{\"handle\":\"" + handle + "\"}").statusCode());
      assertEquals(
          409,
          send(client, winner, "POST", "/handle", "{\"handle\":\"another-handle\"}").statusCode());
    }
  }

  private UUID seedAuthor() throws Exception {
    UUID id = UUID.randomUUID();
    try (var connection = database.getConnection();
        var statement =
            connection.prepareStatement(
                "INSERT INTO authors (id, email, google_subject) VALUES (?, ?, ?)")) {
      statement.setObject(1, id);
      statement.setString(2, id + "@example.test");
      statement.setString(3, "fixture-" + id);
      statement.executeUpdate();
    }
    return id;
  }

  private JsonNode body(HttpResponse<String> response) throws Exception {
    return json.readTree(response.body());
  }

  private HttpResponse<String> send(
      HttpClient client, UUID id, String method, String path, String payload) throws Exception {
    return client.send(request(id, method, path, payload), HttpResponse.BodyHandlers.ofString());
  }

  private HttpRequest request(UUID id, String method, String path, String payload)
      throws Exception {
    return HttpRequest.newBuilder(base.resolve("/api/v1/me" + path))
        .header(
            "Authorization",
            "Bearer "
                + AuthorPublishingFixtures.serviceAssertion(key, "zukx-backend", id.toString()))
        .header("Content-Type", "application/json")
        .method(
            method,
            payload == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(payload))
        .build();
  }
}
