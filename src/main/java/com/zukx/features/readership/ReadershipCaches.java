package com.zukx.features.readership;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * The three small caches that let readership requests skip the database.
 *
 * <ul>
 *   <li><b>gates</b>: "is this article live and public, and who wrote it?", kept for a minute. An
 *       article that was just unpublished may still accept views for up to that minute. A "not
 *       live" answer is kept only briefly, so a freshly published article is not refused for long.
 *   <li><b>counts</b>: the cached views and reads shown to the author, kept for 30 seconds and
 *       nudged in memory as events arrive, so they look nearly live.
 *   <li><b>words</b>: an article's word count, kept for ten minutes, so a reader's pings near the
 *       end do not each scan the published text. It also covers republishing.
 *   <li><b>aliases</b>: which anonymous id a cookie-less browser is counted under today. The
 *       database stays the authority; this only avoids asking it again on every request.
 * </ul>
 */
/**
 * A singleton, not a normal-scoped bean: callers read its cache fields directly, and a client proxy
 * would give them a different, empty copy.
 */
@Singleton
class ReadershipCaches {
  private static final long SECOND = 1_000_000_000L;

  /** {@code author} is null when the article is not live and public. */
  record Gate(UUID author) {}

  record Counts(long views, long reads) {}

  final TtlCache<UUID, Gate> gates;
  final TtlCache<UUID, Counts> counts;
  final TtlCache<String, UUID> aliases;
  final TtlCache<UUID, Integer> words;

  @Inject
  ReadershipCaches() {
    this(System::nanoTime);
  }

  /** Test seam: a clock in nanoseconds. */
  ReadershipCaches(LongSupplier clock) {
    gates = new TtlCache<>(5_000, clock);
    counts = new TtlCache<>(5_000, clock);
    aliases = new TtlCache<>(20_000, clock);
    words = new TtlCache<>(5_000, clock);
  }

  static long gateLifetime(Gate gate) {
    return (gate.author() == null ? 10 : 60) * SECOND;
  }

  static long countsLifetime(Counts counts) {
    return 30 * SECOND;
  }

  static long wordsLifetime(Integer words) {
    return 10L * 60 * SECOND;
  }

  static long aliasLifetime(UUID alias) {
    return 24L * 60 * 60 * SECOND;
  }

  void bumpViews(UUID post) {
    counts.update(post, c -> new Counts(c.views() + 1, c.reads()));
  }

  void bumpReads(UUID post) {
    counts.update(post, c -> new Counts(c.views(), c.reads() + 1));
  }
}
