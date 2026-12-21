package com.zukx.features.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.support.AgentTokens;
import com.zukx.support.EngagementWorld;
import com.zukx.support.McpClient;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Browsers name the page they are calling from in {@code Origin}; agent clients send none. The test
 * configuration allows exactly one origin.
 */
@QuarkusTest
class McpOriginTest {
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @TestHTTPResource URI base;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  McpClient client;

  @BeforeEach
  void client() throws Exception {
    var world = new EngagementWorld(database, json, base, key);
    client = new McpClient(base, AgentTokens.create(world, world.reader()).value());
  }

  @Test
  void aClientThatSendsNoOriginIsUnaffected() throws Exception {
    assertEquals("zukx", client.connect().path("serverInfo").path("name").asText());
  }

  @Test
  void aForeignOriginIsRefusedEvenWithAValidToken() throws Exception {
    for (String origin :
        new String[] {
          "https://evil.example.test",
          "null",
          "http://localhost:3000",
          "https://allowed.example.test.evil.example.test",
          "http://allowed.example.test"
        }) {
      var response =
          client.send(client.post(client.initializeBody()).header("Origin", origin).build());
      assertEquals(403, response.statusCode(), origin);
      assertEquals("", response.body(), origin);
    }
  }

  @Test
  void aListedOriginIsServed() throws Exception {
    var response =
        client.send(
            client
                .post(client.initializeBody())
                .header("Origin", "https://allowed.example.test")
                .build());
    assertEquals(200, response.statusCode(), response.body());
  }

  @Test
  void everyPathAndMethodOfTheEndpointIsCovered() throws Exception {
    for (String path : new String[] {"/mcp", "/mcp/", "/mcp/sse", "/mcp/messages/abc"}) {
      for (String method : new String[] {"GET", "POST", "DELETE", "OPTIONS"}) {
        var request =
            HttpRequest.newBuilder(base.resolve(path))
                .header("Origin", "https://evil.example.test")
                .method(method, BodyPublishers.noBody())
                .build();
        assertEquals(403, client.send(request).statusCode(), method + " " + path);
      }
    }
  }

  @Test
  void theRestOfTheServiceIgnoresTheOrigin() throws Exception {
    var request =
        HttpRequest.newBuilder(base.resolve("/api/v1/health/live"))
            .header("Origin", "https://evil.example.test")
            .build();
    assertEquals(204, client.send(request).statusCode());
  }
}
