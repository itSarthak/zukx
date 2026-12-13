package com.zukx.features.engagement.service;

import com.zukx.features.engagement.api.EngagementErrors;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Per-account sliding-window limits: comments 10 per minute, likes and bookmarks 60, uploads 20.
 * State is in memory per instance, which is enough at launch (research D-18).
 */
@ApplicationScoped
public class EngagementRateLimiter {
  private static final long WINDOW_NANOS = 60_000_000_000L;

  public enum Kind {
    COMMENT,
    LIKE,
    BOOKMARK,
    UPLOAD,
    READERSHIP
  }

  private final Map<String, ArrayDeque<Long>> windows = new ConcurrentHashMap<>();
  private final LongSupplier clock;
  private final int comments;
  private final int likes;
  private final int bookmarks;
  private final int uploads;
  private final int readership;

  @Inject
  public EngagementRateLimiter(
      @ConfigProperty(name = "zukx.engagement.limit.comments", defaultValue = "10") int comments,
      @ConfigProperty(name = "zukx.engagement.limit.likes", defaultValue = "60") int likes,
      @ConfigProperty(name = "zukx.engagement.limit.bookmarks", defaultValue = "60") int bookmarks,
      @ConfigProperty(name = "zukx.upload.limit.per-minute", defaultValue = "20") int uploads,
      @ConfigProperty(name = "zukx.readership.limit.per-minute", defaultValue = "120")
          int readership) {
    this(comments, likes, bookmarks, uploads, readership, System::nanoTime);
  }

  /** Test seam: a custom clock in nanoseconds. */
  public EngagementRateLimiter(int comments, int likes, int bookmarks, LongSupplier clock) {
    this(comments, likes, bookmarks, 20, clock);
  }

  public EngagementRateLimiter(
      int comments, int likes, int bookmarks, int uploads, LongSupplier clock) {
    this(comments, likes, bookmarks, uploads, 120, clock);
  }

  public EngagementRateLimiter(
      int comments, int likes, int bookmarks, int uploads, int readership, LongSupplier clock) {
    this.readership = readership;
    this.comments = comments;
    this.likes = likes;
    this.bookmarks = bookmarks;
    this.uploads = uploads;
    this.clock = clock;
  }

  /** Records one action or throws {@code 429} with {@code Retry-After}. */
  public void check(UUID account, Kind kind) {
    int limit =
        switch (kind) {
          case COMMENT -> comments;
          case LIKE -> likes;
          case BOOKMARK -> bookmarks;
          case UPLOAD -> uploads;
          case READERSHIP -> readership;
        };
    long now = clock.getAsLong();
    var window = windows.computeIfAbsent(kind + ":" + account, key -> new ArrayDeque<>());
    synchronized (window) {
      while (!window.isEmpty() && now - window.peekFirst() >= WINDOW_NANOS) {
        window.pollFirst();
      }
      if (window.size() >= limit) {
        long wait = WINDOW_NANOS - (now - window.peekFirst());
        throw EngagementErrors.rateLimited((wait + 999_999_999L) / 1_000_000_000L);
      }
      window.addLast(now);
    }
  }

  /** Runs every few minutes so the map holds only accounts active in the last minute. */
  @Scheduled(every = "5m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void evictOnSchedule() {
    evictIdle();
  }

  /** Drops idle windows so the map cannot grow without bound. */
  public void evictIdle() {
    long now = clock.getAsLong();
    windows
        .entrySet()
        .removeIf(
            entry -> {
              var window = entry.getValue();
              synchronized (window) {
                return window.isEmpty() || now - window.peekLast() >= WINDOW_NANOS;
              }
            });
  }
}
