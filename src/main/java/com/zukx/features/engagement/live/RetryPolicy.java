package com.zukx.features.engagement.live;

import java.time.Duration;
import java.util.List;
import java.util.function.DoubleSupplier;

/** When a failed send is tried again. Jitter and the provider's Retry-After only lengthen waits. */
public final class RetryPolicy {
  /** Bounds how long a provider's Retry-After can postpone an attempt. */
  public static final Duration MAX_RETRY_AFTER = Duration.ofMinutes(2);

  /** The wait before the next attempt, or {@code last} once the retries are used up. */
  public record Decision(Duration delay, boolean last) {}

  private final List<Duration> delays;
  private final double jitter;
  private final DoubleSupplier random;

  /**
   * @param delays waits before the first, second, ... retry
   * @param jitter extra wait as a fraction of the delay, up to this much
   * @param random a value in [0, 1); injected so tests are deterministic
   */
  public RetryPolicy(List<Duration> delays, double jitter, DoubleSupplier random) {
    this.delays = List.copyOf(delays);
    this.jitter = jitter;
    this.random = random;
  }

  /** The number of attempts that can fail before a row ends as failed. */
  public int maxFailures() {
    return delays.size() + 1;
  }

  /**
   * @param failures failed attempts so far, including the one that just failed
   * @param retryAfter the provider's wait, or zero
   */
  public Decision next(int failures, Duration retryAfter) {
    if (failures > delays.size()) {
      return new Decision(Duration.ZERO, true);
    }
    Duration delay = delays.get(failures - 1);
    if (jitter > 0) {
      delay = delay.plusNanos((long) (delay.toNanos() * jitter * random.getAsDouble()));
    }
    Duration wait = retryAfter.compareTo(MAX_RETRY_AFTER) > 0 ? MAX_RETRY_AFTER : retryAfter;
    if (wait.compareTo(delay) > 0) {
      delay = wait;
    }
    return new Decision(delay, false);
  }
}
