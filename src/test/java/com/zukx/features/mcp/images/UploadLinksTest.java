package com.zukx.features.mcp.images;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zukx.features.mcp.McpToolFailure;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class UploadLinksTest {
  private final AtomicReference<Instant> now =
      new AtomicReference<>(Instant.parse("2026-12-22T10:00:00Z"));
  private final UploadLinks links = new UploadLinks(now::get);
  private final UUID account = UUID.randomUUID();
  private final UUID token = UUID.randomUUID();

  @Test
  void aLinkIsLongRandomAndRemembersWhoMadeIt() {
    var secrets = new HashSet<String>();
    for (int i = 0; i < 5; i++) {
      var issued = links.issue(account, token);
      // 32 random bytes in URL-safe base64.
      assertTrue(issued.secret().matches("[A-Za-z0-9_-]{43}"), issued.secret());
      assertEquals(now.get().plus(Duration.ofMinutes(10)), issued.expiresAt());
      secrets.add(issued.secret());
    }
    assertEquals(5, secrets.size());
    var link = links.consume(secrets.iterator().next()).orElseThrow();
    assertEquals(account, link.account());
    assertEquals(token, link.tokenId());
  }

  @Test
  void aLinkIsSpentByItsFirstUse() {
    String secret = links.issue(account, token).secret();
    assertTrue(links.isOpen(secret));
    assertTrue(links.isOpen(secret), "looking does not spend it");
    assertTrue(links.consume(secret).isPresent());
    assertFalse(links.isOpen(secret));
    assertTrue(links.consume(secret).isEmpty());
  }

  @Test
  void onlyOneOfManyConcurrentUsesGetsTheLink() throws Exception {
    String secret = links.issue(account, token).secret();
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var uses = new ArrayList<Future<Boolean>>();
      for (int i = 0; i < 50; i++) {
        uses.add(pool.submit(() -> links.consume(secret).isPresent()));
      }
      int won = 0;
      for (var use : uses) {
        won += use.get() ? 1 : 0;
      }
      assertEquals(1, won);
    }
  }

  @Test
  void anExpiredOrUnknownLinkIsNothing() {
    String secret = links.issue(account, token).secret();
    for (String other : new String[] {"", "nothing", secret + "a", secret.substring(1), null}) {
      assertFalse(links.isOpen(other));
      assertTrue(links.consume(other).isEmpty());
    }
    now.set(now.get().plus(Duration.ofMinutes(10)).minusSeconds(1));
    assertTrue(links.isOpen(secret));
    now.set(now.get().plusSeconds(1));
    assertFalse(links.isOpen(secret));
    assertTrue(links.consume(secret).isEmpty());
  }

  @Test
  void anAccountHoldsFiveUnusedLinksAtMost() {
    var first = links.issue(account, token);
    for (int i = 0; i < 4; i++) {
      links.issue(account, UUID.randomUUID());
    }
    var refused = assertThrows(McpToolFailure.class, () -> links.issue(account, token));
    assertEquals("TOO_MANY_UPLOAD_LINKS", refused.code());
    links.issue(UUID.randomUUID(), token);

    links.consume(first.secret());
    links.issue(account, token);
    assertThrows(McpToolFailure.class, () -> links.issue(account, token));

    now.set(now.get().plus(Duration.ofMinutes(10)));
    links.issue(account, token);
  }

  @Test
  void theNumberOfLinksInMemoryIsBounded() {
    for (int i = 0; i < 1_000; i++) {
      links.issue(UUID.randomUUID(), token);
    }
    assertThrows(McpToolFailure.class, () -> links.issue(account, token));
    now.set(now.get().plus(Duration.ofMinutes(10)));
    links.issue(account, token);
  }
}
