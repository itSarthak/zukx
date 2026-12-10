package com.zukx.features.engagement.live;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class CircuitBreakerTest {
  private final AtomicLong now = new AtomicLong(1_000_000_000L);
  private final CircuitBreaker breaker = new CircuitBreaker(3, Duration.ofSeconds(30), now::get);

  @Test
  void staysClosedUntilThreeFailuresInARow() {
    breaker.failure();
    breaker.failure();
    assertTrue(breaker.allow());
    breaker.success();
    breaker.failure();
    breaker.failure();
    assertTrue(breaker.allow(), "A success in between resets the run");
    breaker.failure();
    assertFalse(breaker.allow());
    assertEquals(Duration.ofSeconds(30), breaker.remaining());
  }

  @Test
  void letsOneProbeThroughAfterThePauseAndReopensIfItFails() {
    for (int i = 0; i < 3; i++) {
      breaker.failure();
    }
    now.addAndGet(Duration.ofSeconds(31).toNanos());
    assertTrue(breaker.allow());
    assertEquals(Duration.ZERO, breaker.remaining());
    breaker.failure();
    assertFalse(breaker.allow(), "A failed probe reopens it at once");
    now.addAndGet(Duration.ofSeconds(31).toNanos());
    breaker.success();
    breaker.failure();
    assertTrue(breaker.allow(), "A good probe starts the count again");
  }
}
