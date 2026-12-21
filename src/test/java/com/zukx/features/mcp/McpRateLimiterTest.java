package com.zukx.features.mcp;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zukx.features.engagement.api.EngagementErrors.RateLimitedException;
import com.zukx.features.mcp.McpRateLimiter.Kind;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class McpRateLimiterTest {
  private final AtomicLong nanos = new AtomicLong();
  private final McpRateLimiter limiter = new McpRateLimiter(120, 60, 20, 10, nanos::get);
  private final UUID account = UUID.randomUUID();

  private void advance(Duration time) {
    nanos.addAndGet(time.toNanos());
  }

  private void use(Kind kind, int times) {
    for (int i = 0; i < times; i++) {
      limiter.check(account, kind);
    }
  }

  private long retryAfter(Kind kind) {
    return assertThrows(RateLimitedException.class, () -> limiter.check(account, kind))
        .retryAfterSeconds();
  }

  @Test
  void allowsTheDocumentedNumberPerWindowAndSaysWhenToRetry() {
    use(Kind.READ, 120);
    use(Kind.EDIT, 60);
    use(Kind.NEW_DRAFT, 20);
    use(Kind.PUBLISH, 10);
    assertEquals(60, retryAfter(Kind.READ));
    assertEquals(60, retryAfter(Kind.EDIT));
    assertEquals(3600, retryAfter(Kind.NEW_DRAFT));
    assertEquals(3600, retryAfter(Kind.PUBLISH));
  }

  @Test
  void minuteAndHourWindowsSlide() {
    use(Kind.READ, 120);
    use(Kind.NEW_DRAFT, 20);
    advance(Duration.ofSeconds(59));
    assertEquals(1, retryAfter(Kind.READ));
    advance(Duration.ofSeconds(1));
    assertDoesNotThrow(() -> limiter.check(account, Kind.READ));
    assertEquals(3540, retryAfter(Kind.NEW_DRAFT));
    advance(Duration.ofMinutes(59));
    assertDoesNotThrow(() -> limiter.check(account, Kind.NEW_DRAFT));
  }

  @Test
  void eachAccountHasItsOwnAllowanceAndARefusalIsNotCounted() {
    use(Kind.PUBLISH, 10);
    assertDoesNotThrow(() -> limiter.check(UUID.randomUUID(), Kind.PUBLISH));
    advance(Duration.ofMinutes(30));
    for (int i = 0; i < 5; i++) {
      retryAfter(Kind.PUBLISH);
    }
    advance(Duration.ofMinutes(30));
    assertDoesNotThrow(() -> use(Kind.PUBLISH, 10));
  }

  @Test
  void forgetsIdleAccountsButNotOnesStillInsideAnHourlyWindow() {
    limiter.check(account, Kind.READ);
    use(Kind.PUBLISH, 10);
    advance(Duration.ofMinutes(5));
    limiter.evictIdle();
    assertEquals(1, limiter.tracked());
    assertEquals(3300, retryAfter(Kind.PUBLISH));
    advance(Duration.ofHours(1));
    limiter.evictIdle();
    assertEquals(0, limiter.tracked());
  }
}
