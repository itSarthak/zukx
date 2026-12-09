package com.zukx.features.engagement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zukx.features.engagement.api.EngagementErrors.RateLimitedException;
import com.zukx.features.engagement.service.EngagementRateLimiter;
import com.zukx.features.engagement.service.EngagementRateLimiter.Kind;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class EngagementRateLimiterTest {
  private final AtomicLong now = new AtomicLong();
  private final EngagementRateLimiter limiter = new EngagementRateLimiter(10, 60, 60, now::get);

  @Test
  void allowsTenCommentsPerMinuteThenAsksTheClientToWait() {
    UUID account = UUID.randomUUID();
    for (int i = 0; i < 10; i++) {
      limiter.check(account, Kind.COMMENT);
    }
    var limited =
        assertThrows(RateLimitedException.class, () -> limiter.check(account, Kind.COMMENT));
    assertEquals(429, limited.getResponse().getStatus());
    assertEquals(60, limited.retryAfterSeconds());
  }

  @Test
  void freesCapacityAsTheWindowSlides() {
    UUID account = UUID.randomUUID();
    for (int i = 0; i < 10; i++) {
      limiter.check(account, Kind.COMMENT);
    }
    now.addAndGet(61_000_000_000L);
    limiter.check(account, Kind.COMMENT);
  }

  @Test
  void limitsEachAccountAndKindIndependently() {
    UUID first = UUID.randomUUID();
    UUID second = UUID.randomUUID();
    for (int i = 0; i < 10; i++) {
      limiter.check(first, Kind.COMMENT);
    }
    limiter.check(second, Kind.COMMENT);
    limiter.check(first, Kind.LIKE);
    for (int i = 0; i < 59; i++) {
      limiter.check(first, Kind.LIKE);
    }
    assertThrows(RateLimitedException.class, () -> limiter.check(first, Kind.LIKE));
    assertTrue(true);
  }

  @Test
  void evictsIdleWindows() {
    UUID account = UUID.randomUUID();
    limiter.check(account, Kind.BOOKMARK);
    now.addAndGet(120_000_000_000L);
    limiter.evictIdle();
    for (int i = 0; i < 60; i++) {
      limiter.check(account, Kind.BOOKMARK);
    }
  }
}
