package com.zukx.features.engagement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zukx.support.AuthorPublishingFixtures;
import com.zukx.support.EngagementApi;
import com.zukx.support.OwnerApi;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

@QuarkusTest
class EngagementLoggingTest {
  private static final String SEEDED_BODY = "seeded-private-comment-body";

  @Inject AgroalDataSource database;
  @TestHTTPResource URI base;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  @Test
  void logsFailedEngagementWritesWithContextAndWithoutSensitiveValues() throws Exception {
    UUID reader = OwnerApi.author(database);
    String email = reader + "@example.test";
    String token =
        AuthorPublishingFixtures.serviceAssertion(key, "zukx-backend", reader.toString());
    var messages = new StringBuilder();
    var logger = Logger.getLogger("com.zukx");
    var handler =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            messages.append(record.getMessage());
            for (Throwable cause = record.getThrown(); cause != null; cause = cause.getCause()) {
              messages.append(cause);
            }
            if (record.getParameters() != null) {
              for (Object parameter : record.getParameters()) {
                messages.append(parameter);
              }
            }
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    logger.addHandler(handler);
    try (var http = HttpClient.newHttpClient()) {
      UUID missingPost = UUID.randomUUID();
      var response =
          http.send(
              EngagementApi.send(
                  base,
                  key,
                  reader,
                  "POST",
                  "/posts/" + missingPost + "/comments",
                  EngagementApi.comment(UUID.randomUUID(), null, SEEDED_BODY)),
              BodyHandlers.ofString());
      assertEquals(404, response.statusCode());
      String correlation = response.headers().firstValue("x-correlation-id").orElseThrow();
      assertTrue(
          messages
              .toString()
              .contains(
                  "operation=engagement_comments code=NOT_FOUND correlationId=" + correlation),
          messages.toString());

      var unauthenticated =
          http.send(
              EngagementApi.send(base, key, null, "PUT", "/posts/" + missingPost + "/like", null),
              BodyHandlers.ofString());
      assertEquals(401, unauthenticated.statusCode());
      assertTrue(messages.toString().contains("operation=engagement_like code=UNAUTHENTICATED"));

      var tooLong =
          http.send(
              EngagementApi.send(
                  base,
                  key,
                  reader,
                  "POST",
                  "/posts/" + missingPost + "/comments",
                  EngagementApi.comment(UUID.randomUUID(), null, SEEDED_BODY.repeat(400))),
              BodyHandlers.ofString());
      assertTrue(tooLong.statusCode() == 404 || tooLong.statusCode() == 422);

      String logged = messages.toString();
      assertFalse(logged.contains(SEEDED_BODY), "Comment bodies must never be logged");
      assertFalse(logged.contains(email), "Emails must never be logged");
      assertFalse(logged.contains(token), "Service assertions must never be logged");
      assertFalse(response.body().contains(SEEDED_BODY));
    } finally {
      logger.removeHandler(handler);
    }
  }
}
