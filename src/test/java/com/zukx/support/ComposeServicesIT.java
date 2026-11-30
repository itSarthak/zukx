package com.zukx.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.Properties;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ComposeServicesIT {
  private static final Properties FIXTURES = new Properties();

  @BeforeAll
  static void loadFixtureSettings() throws IOException {
    try (var input = ComposeServicesIT.class.getResourceAsStream("/application.properties")) {
      FIXTURES.load(input);
    }
  }

  @Test
  void connectsToTheIsolatedPostgresDatabase() throws Exception {
    try (var database =
            DriverManager.getConnection(
                FIXTURES.getProperty("quarkus.datasource.jdbc.url"),
                FIXTURES.getProperty("quarkus.datasource.username"),
                FIXTURES.getProperty("quarkus.datasource.password"));
        var statement = database.createStatement();
        var result = statement.executeQuery("SELECT current_database(), current_user")) {
      assertTrue(result.next());
      assertEquals("zukx_test", result.getString(1));
      assertEquals("zukx_test", result.getString(2));
    }
  }

  @Test
  void minioIsReadyAndDisallowsAnonymousBucketListing() throws Exception {
    try (var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
      assertEquals(
          200, http.send(get("/minio/health/ready"), BodyHandlers.discarding()).statusCode());
      assertEquals(
          403,
          http.send(
                  get("/" + FIXTURES.getProperty("zukx.storage.bucket")), BodyHandlers.discarding())
              .statusCode());
    }
  }

  private static HttpRequest get(String path) {
    return HttpRequest.newBuilder(URI.create(FIXTURES.getProperty("zukx.storage.endpoint") + path))
        .timeout(Duration.ofSeconds(5))
        .GET()
        .build();
  }
}
