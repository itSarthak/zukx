package com.zukx.features.readership;

import java.sql.SQLException;
import java.util.Collection;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;

/**
 * A small bounded cache whose entries expire. It exists so repeated requests for the same article
 * do not each ask the database the same question, which keeps a serverless database asleep.
 *
 * <p>It is per process. Staleness is bounded by each entry's lifetime, and the owner decides what
 * may be stale (see {@link ReadershipCaches}). When it fills up it simply starts over.
 */
final class TtlCache<K, V> {
  /** Reads a value from the source of truth on a miss. */
  @FunctionalInterface
  interface Loader<K, V> {
    V load(K key) throws SQLException;
  }

  /** How long a freshly loaded value may be served, in nanoseconds. */
  @FunctionalInterface
  interface Lifetime<V> {
    long nanos(V value);
  }

  private record Entry<V>(V value, long expiresAt) {}

  private final ConcurrentHashMap<K, Entry<V>> entries = new ConcurrentHashMap<>();

  /** Bumped by every invalidation, so a load that started before one is not stored after it. */
  private final AtomicLong generation = new AtomicLong();

  private final int maxEntries;
  private final LongSupplier clock;

  TtlCache(int maxEntries, LongSupplier clock) {
    this.maxEntries = maxEntries;
    this.clock = clock;
  }

  V get(K key, Loader<K, V> loader, Lifetime<V> lifetime) throws SQLException {
    long now = clock.getAsLong();
    Entry<V> known = entries.get(key);
    if (known != null && now - known.expiresAt() < 0) {
      return known.value();
    }
    long before = generation.get();
    V loaded = loader.load(key);
    if (entries.size() >= maxEntries) {
      entries.clear();
    }
    var entry = new Entry<>(loaded, now + lifetime.nanos(loaded));
    entries.put(key, entry);
    if (generation.get() != before) {
      // An invalidation ran while this value was loading, so it may already be out of date.
      // Serve it to this caller only; removing this exact entry leaves a newer fill alone.
      entries.remove(key, entry);
    }
    return loaded;
  }

  /** The cached value when present and fresh; otherwise null. Never loads. */
  V peek(K key) {
    Entry<V> known = entries.get(key);
    return known != null && clock.getAsLong() - known.expiresAt() < 0 ? known.value() : null;
  }

  /** Changes a cached value in place, keeping its expiry. Does nothing when absent. */
  void update(K key, UnaryOperator<V> change) {
    entries.computeIfPresent(key, (k, e) -> new Entry<>(change.apply(e.value()), e.expiresAt()));
  }

  void removeAll(Collection<K> keys) {
    generation.incrementAndGet();
    keys.forEach(entries::remove);
  }

  void clear() {
    generation.incrementAndGet();
    entries.clear();
  }

  int size() {
    return entries.size();
  }
}
