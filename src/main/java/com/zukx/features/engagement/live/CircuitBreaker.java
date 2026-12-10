package com.zukx.features.engagement.live;

import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * Stops sending after a run of failed requests, so an outage neither burns the retry budget of
 * every waiting row nor keeps a small CPU busy. After the pause one request goes through as a
 * probe: success closes the breaker, another failure reopens it at once.
 */
public final class CircuitBreaker {
  private final int threshold;
  private final long openNanos;
  private final LongSupplier clock;
  private int failures;
  private long openUntil;
  private boolean open;

  public CircuitBreaker(int threshold, Duration openFor, LongSupplier nanoClock) {
    this.threshold = threshold;
    this.openNanos = openFor.toNanos();
    this.clock = nanoClock;
  }

  /** True when a request may be sent now. */
  public synchronized boolean allow() {
    return !open || clock.getAsLong() - openUntil >= 0;
  }

  /** How long until a request may be sent, or zero. */
  public synchronized Duration remaining() {
    if (!open) {
      return Duration.ZERO;
    }
    long left = openUntil - clock.getAsLong();
    return left > 0 ? Duration.ofNanos(left) : Duration.ZERO;
  }

  public synchronized void success() {
    failures = 0;
    open = false;
  }

  public synchronized void failure() {
    failures++;
    if (failures >= threshold) {
      open = true;
      openUntil = clock.getAsLong() + openNanos;
    }
  }
}
