package com.zukx.features.engagement.live;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class RetryPolicyTest {
  private static final List<Duration> DELAYS =
      List.of(Duration.ofSeconds(2), Duration.ofSeconds(10), Duration.ofSeconds(45));

  @Test
  void waitsLongerEachTimeAndEndsAfterTheLastRetry() {
    var policy = new RetryPolicy(DELAYS, 0, () -> 0);
    assertEquals(Duration.ofSeconds(2), policy.next(1, Duration.ZERO).delay());
    assertEquals(Duration.ofSeconds(10), policy.next(2, Duration.ZERO).delay());
    assertEquals(Duration.ofSeconds(45), policy.next(3, Duration.ZERO).delay());
    assertFalse(policy.next(3, Duration.ZERO).last());
    assertTrue(policy.next(4, Duration.ZERO).last());
    assertEquals(4, policy.maxFailures());
  }

  @Test
  void jitterOnlyLengthensTheWait() {
    assertEquals(
        Duration.ofSeconds(2),
        new RetryPolicy(DELAYS, 0.25, () -> 0).next(1, Duration.ZERO).delay());
    assertEquals(
        Duration.ofMillis(2250),
        new RetryPolicy(DELAYS, 0.25, () -> 0.5).next(1, Duration.ZERO).delay());
    var longest = new RetryPolicy(DELAYS, 0.25, () -> 0.9999).next(1, Duration.ZERO).delay();
    assertTrue(longest.compareTo(Duration.ofSeconds(2)) > 0);
    assertTrue(longest.compareTo(Duration.ofMillis(2500)) <= 0);
  }

  @Test
  void theProvidersRetryAfterWinsWhenLongerButIsCapped() {
    var policy = new RetryPolicy(DELAYS, 0, () -> 0);
    assertEquals(Duration.ofSeconds(30), policy.next(1, Duration.ofSeconds(30)).delay());
    assertEquals(Duration.ofSeconds(2), policy.next(1, Duration.ofMillis(500)).delay());
    assertEquals(RetryPolicy.MAX_RETRY_AFTER, policy.next(1, Duration.ofHours(1)).delay());
  }
}
