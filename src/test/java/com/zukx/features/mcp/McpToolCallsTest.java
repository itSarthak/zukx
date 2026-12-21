package com.zukx.features.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zukx.features.mcp.McpRateLimiter.Kind;
import com.zukx.features.mcp.auth.Scope;
import io.quarkiverse.mcp.server.ToolCallException;
import io.quarkus.security.runtime.QuarkusPrincipal;
import io.quarkus.security.runtime.QuarkusSecurityIdentity;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What happens when a tool fails with an {@link Error} instead of an exception. */
class McpToolCallsTest {
  private static final Logger LOGGER = Logger.getLogger(McpToolCalls.class.getName());

  private final UUID account = UUID.randomUUID();
  private final UUID token = UUID.randomUUID();
  private final McpToolCalls calls = new McpToolCalls();
  private final List<String> lines = new ArrayList<>();
  private final Handler handler =
      new Handler() {
        @Override
        public void publish(LogRecord record) {
          lines.add(record.getMessage());
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
      };

  @BeforeEach
  void wire() {
    calls.identity =
        QuarkusSecurityIdentity.builder()
            .setPrincipal(new QuarkusPrincipal(account.toString()))
            .addAttribute("zukx.tokenId", token)
            .addRole(Scope.POSTS_READ.value())
            .build();
    calls.limiter = new McpRateLimiter(10, 10, 10, 10, System::nanoTime);
    calls.request = new CurrentVertxRequest();
    LOGGER.addHandler(handler);
  }

  @AfterEach
  void stopListening() {
    LOGGER.removeHandler(handler);
  }

  private Object run(Error error) {
    return calls.run(
        "get_post",
        Scope.POSTS_READ,
        Kind.READ,
        caller -> {
          throw error;
        });
  }

  private String outcome() {
    return "operation=mcp_tool tool=get_post tokenId=%s accountId=%s outcome=INTERNAL_ERROR"
        .formatted(token, account);
  }

  @Test
  void anErrorTheServerSurvivesBecomesAToolError() {
    for (Error error :
        new Error[] {
          new StackOverflowError("secret content"),
          new AssertionError("secret content"),
          new NoClassDefFoundError("secret content")
        }) {
      lines.clear();
      var refused = assertThrows(ToolCallException.class, () -> run(error));
      assertEquals(
          "ZUKX could not complete the request. Try again in a moment.", refused.getMessage());
      assertEquals(
          List.of(
              "operation=mcp_tool tool=get_post exception=" + error.getClass().getName(),
              outcome()),
          lines);
    }
  }

  @Test
  void runningOutOfMemoryIsNotCaught() {
    var error = new OutOfMemoryError("test");
    assertEquals(error, assertThrows(OutOfMemoryError.class, () -> run(error)));
    assertEquals(List.of(outcome()), lines);
  }
}
