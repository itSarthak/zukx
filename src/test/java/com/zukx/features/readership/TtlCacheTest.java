package com.zukx.features.readership;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class TtlCacheTest {
  private static final long SECOND = 1_000_000_000L;
  private final AtomicLong now = new AtomicLong();
  private final TtlCache<String, Integer> cache = new TtlCache<>(3, now::get);
  private final AtomicInteger loads = new AtomicInteger();

  private int load(String key) {
    return cache.peek(key) == null ? loads.incrementAndGet() : -1;
  }

  @Test
  void asksTheSourceOnceWhileFresh() throws Exception {
    for (int i = 0; i < 4; i++) {
      assertEquals(1, cache.get("a", k -> loads.incrementAndGet(), v -> 60 * SECOND));
    }
    assertEquals(1, loads.get());
  }

  @Test
  void asksAgainOnceExpired() throws Exception {
    cache.get("a", k -> loads.incrementAndGet(), v -> 60 * SECOND);
    now.addAndGet(59 * SECOND);
    assertEquals(1, cache.get("a", k -> loads.incrementAndGet(), v -> 60 * SECOND));
    now.addAndGet(2 * SECOND);
    assertEquals(2, cache.get("a", k -> loads.incrementAndGet(), v -> 60 * SECOND));
  }

  @Test
  void eachValueChoosesItsOwnLifetime() throws Exception {
    // A "no" answer is kept briefly, a "yes" for longer.
    cache.get("no", k -> 0, v -> v == 0 ? 10 * SECOND : 60 * SECOND);
    cache.get("yes", k -> 1, v -> v == 0 ? 10 * SECOND : 60 * SECOND);
    now.addAndGet(11 * SECOND);
    assertNull(cache.peek("no"));
    assertEquals(1, cache.peek("yes"));
  }

  @Test
  void updatesInPlaceKeepingTheExpiry() throws Exception {
    cache.get("a", k -> 5, v -> 60 * SECOND);
    now.addAndGet(30 * SECOND);
    cache.update("a", v -> v + 1);
    assertEquals(6, cache.peek("a"));
    now.addAndGet(31 * SECOND);
    assertNull(cache.peek("a"));
    cache.update("absent", v -> v + 1);
    assertNull(cache.peek("absent"));
  }

  @Test
  void removesWhatIsAskedAndStaysBounded() throws Exception {
    for (String key : List.of("a", "b", "c")) {
      cache.get(key, k -> 1, v -> 60 * SECOND);
    }
    cache.removeAll(List.of("a"));
    assertNull(cache.peek("a"));
    cache.get("d", k -> 1, v -> 60 * SECOND);
    cache.get("e", k -> 1, v -> 60 * SECOND);
    cache.get("f", k -> 1, v -> 60 * SECOND);
    cache.get("g", k -> 1, v -> 60 * SECOND);
    assertEquals(true, cache.size() <= 3);
  }
}
