package com.zukx.features.media;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.support.OwnerApi;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

@QuarkusTest
class OwnerMediaIT {
  private static final byte[] PNG =
      Base64.getDecoder()
          .decode(
              "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZkAAAAASUVORK5CYII=");
  @TestHTTPResource URI base;
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  @Test
  void streamsOnlyOwnedValidatedImagesAndLeavesOriginalAfterRejectedReplacement() throws Exception {
    UUID owner = OwnerApi.author(database);
    UUID other = OwnerApi.author(database);
    try (var http = HttpClient.newHttpClient()) {
      var upload = http.send(upload(owner, "image/png", PNG), BodyHandlers.ofString());
      assertEquals(201, upload.statusCode());
      var metadata = json.readTree(upload.body());
      assertFalse(metadata.has("storageKey"));
      assertEquals("/media/" + metadata.path("id").asText(), metadata.path("path").asText());
      String path = "/assets/" + metadata.path("id").asText() + "/content";
      assertEquals(
          404,
          http.send(
                  OwnerApi.request(base, key, other, path).GET().build(), BodyHandlers.discarding())
              .statusCode());
      assertEquals(
          422,
          http.send(upload(owner, "image/png", new byte[] {1, 2, 3}), BodyHandlers.discarding())
              .statusCode());
      byte[] svg =
          "<svg xmlns=\"http://www.w3.org/2000/svg\" onload=\"alert(1)\"/>"
              .getBytes(StandardCharsets.UTF_8);
      assertEquals(
          422,
          http.send(upload(owner, "image/svg+xml", svg), BodyHandlers.discarding()).statusCode());
      var content =
          http.send(
              OwnerApi.request(base, key, owner, path).GET().build(), BodyHandlers.ofByteArray());
      assertEquals(200, content.statusCode());
      assertEquals("no-store", content.headers().firstValue("cache-control").orElseThrow());
      assertArrayEquals(PNG, content.body());
    }
  }

  private java.net.http.HttpRequest upload(UUID owner, String mime, byte[] content)
      throws Exception {
    String boundary = "zukx-fixture";
    var body = new ByteArrayOutputStream();
    body.write(
        ("--"
                + boundary
                + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"test\"\r\n"
                + "Content-Type: "
                + mime
                + "\r\n\r\n")
            .getBytes(StandardCharsets.US_ASCII));
    body.write(content);
    body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII));
    return OwnerApi.request(base, key, owner, "/assets")
        .header("Content-Type", "multipart/form-data; boundary=" + boundary)
        .POST(BodyPublishers.ofByteArray(body.toByteArray()))
        .build();
  }
}
