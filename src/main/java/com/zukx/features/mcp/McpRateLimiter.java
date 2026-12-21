package com.zukx.features.mcp;

import com.zukx.features.engagement.api.EngagementErrors;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Sliding-window limits for agents, per account across all of its tokens: requests of any kind,
 * reads and edits a minute, new drafts and publications an hour. State is in memory, which is right
 * for one instance; a window never holds more entries than its limit.
 */
@ApplicationScoped
public class McpRateLimiter {
  public enum Kind {
    REQUEST(Duration.ofMinutes(1)),
    READ(Duration.ofMinutes(1)),
    EDIT(Duration.ofMinutes(1)),
    NEW_DRAFT(Duration.ofHours(1)),
    PUBLISH(Duration.ofHours(1));

    private final long window;

    Kind(Duration window) {
      this.window = window.toNanos();
    }
  }

  private record Key(UUID account, Kind kind) {}

  private final Map<Key, ArrayDeque<Long>> windows = new ConcurrentHashMap<>();
  private final LongSupplier clock;
  private final Map<Kind, Integer> limits;

  @Inject
  public McpRateLimiter(
      @ConfigProperty(name = "zukx.mcp.limit.requests", defaultValue = "300") int requests,
      @ConfigProperty(name = "zukx.mcp.limit.reads", defaultValue = "120") int reads,
      @ConfigProperty(name = "zukx.mcp.limit.edits", defaultValue = "60") int edits,
      @ConfigProperty(name = "zukx.mcp.limit.new-drafts", defaultValue = "20") int newDrafts,
      @ConfigProperty(name = "zukx.mcp.limit.publishes", defaultValue = "10") int publishes) {
    this(requests, reads, edits, newDrafts, publishes, System::nanoTime);
  }

  /** Test seam: a custom clock in nanoseconds. */
  McpRateLimiter(int reads, int edits, int newDrafts, int publishes, LongSupplier clock) {
    this(300, reads, edits, newDrafts, publishes, clock);
  }

  private McpRateLimiter(
      int requests, int reads, int edits, int newDrafts, int publishes, LongSupplier clock) {
    this.limits =
        Map.of(
            Kind.REQUEST, requests,
            Kind.READ, reads,
            Kind.EDIT, edits,
            Kind.NEW_DRAFT, newDrafts,
            Kind.PUBLISH, publishes);
    this.clock = clock;
  }

  /** Records one action, or throws a {@code 429} that says how long to wait. */
  public void check(UUID account, Kind kind) {
    long now = clock.getAsLong();
    long[] wait = new long[1];
    // compute() keeps eviction from dropping a window between finding it and adding to it.
    windows.compute(
        new Key(account, kind),
        (key, existing) -> {
          var window = existing == null ? new ArrayDeque<Long>() : existing;
          while (!window.isEmpty() && now - window.peekFirst() >= kind.window) {
            window.pollFirst();
          }
          if (window.size() >= limits.get(kind)) {
            wait[0] = window.isEmpty() ? kind.window : kind.window - (now - window.peekFirst());
          } else {
            window.addLast(now);
          }
          return window;
        });
    if (wait[0] > 0) {
      throw EngagementErrors.rateLimited((wait[0] + 999_999_999L) / 1_000_000_000L);
    }
  }

  int tracked() {
    return windows.size();
  }

  @Scheduled(every = "5m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void evictOnSchedule() {
    evictIdle();
  }

  /** Drops windows with nothing left to count, so the map cannot grow without bound. */
  void evictIdle() {
    long now = clock.getAsLong();
    for (Key key : windows.keySet()) {
      windows.computeIfPresent(
          key,
          (k, window) ->
              window.isEmpty() || now - window.peekLast() >= k.kind().window ? null : window);
    }
  }
}
