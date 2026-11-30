package com.zukx.shared;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zukx.support.AuthorPublishingFixtures;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.SecurityContext;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

@QuarkusTest
public class RequestBoundaryIT {
  private static final String PREFIX = "/api/v1/me/boundary-test";
  private static final String OWNER = "ba6036ee-a23d-4409-8d0c-ac5806e8365f";

  @TestHTTPResource URI base;

  @Inject
  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  @Test
  void rejectsUnverifiedIdentityAndUsesOnlyTheSignedClaim() throws Exception {
    assertEquals(401, get(PREFIX, null).statusCode());
    assertEquals(401, get(PREFIX, sign("another-service", OWNER)).statusCode());
    assertEquals(401, get(PREFIX, sign("zukx-backend", "")).statusCode());
    var accepted = get(PREFIX, sign("zukx-backend", OWNER));
    assertEquals(200, accepted.statusCode());
    assertEquals(OWNER, accepted.body());
    assertEquals("no-store", accepted.headers().firstValue("cache-control").orElseThrow());
  }

  @Test
  void returnsAndLogsSafeErrors() throws Exception {
    var logged = new StringBuilder();
    var logger = Logger.getLogger("com.zukx.shared.http");
    var capture =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            logged.append(record.getMessage()).append(' ').append(record.getThrown());
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    logger.addHandler(capture);
    try {
      var response = get(PREFIX + "/failure?code=callback-credential", sign("zukx-backend", OWNER));
      assertEquals(500, response.statusCode());
      String correlation = response.headers().firstValue("x-correlation-id").orElseThrow();
      UUID.fromString(correlation);
      assertTrue(response.body().contains("INTERNAL_ERROR"));
      assertTrue(logged.toString().contains(correlation));
      for (String secret :
          new String[] {
            "callback-credential", "nested-token", "abc@example.test", "client-secret"
          }) {
        assertFalse(response.body().contains(secret));
        assertFalse(logged.toString().contains(secret));
      }
    } finally {
      logger.removeHandler(capture);
    }
  }

  private HttpResponse<String> get(String path, String token) throws Exception {
    var request =
        HttpRequest.newBuilder(base.resolve(path))
            .header("X-Author-Id", UUID.randomUUID().toString());
    if (token != null) {
      request.header("Authorization", "Bearer " + token);
    }
    try (var client = HttpClient.newHttpClient()) {
      return client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }
  }

  private String sign(String audience, String subject) throws Exception {
    return AuthorPublishingFixtures.serviceAssertion(key, audience, subject);
  }

  @Path(PREFIX)
  public static class BoundaryResource {
    @GET
    public String owner(@Context SecurityContext security) {
      var principal = security.getUserPrincipal();
      return principal == null ? "unverified" : principal.getName();
    }

    @GET
    @Path("/failure")
    public String fail() {
      throw new IllegalStateException(
          "client-secret", new IllegalArgumentException("nested-token abc@example.test"));
    }
  }
}
