package com.zukx.features.readership;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Collects reading progress in memory so the database is written to in batches, not per ping.
 *
 * <p>Per (article, visitor) it keeps what arrived since the last flush (the <em>delta</em>) and the
 * totals for this page session. The session totals answer "has this visitor read it?" at once, so
 * the page can stop pinging. The database totals decide for good when the delta is flushed, and
 * they can only be larger, so the two never disagree in the wrong direction.
 *
 * <p>This class knows nothing about the database or timers; it is pure, so it is easy to test.
 */
final class ProgressBuffer {
  record Key(UUID post, String visitor) {}

  /** A visitor's unwritten progress, handed to the flush. */
  record Pending(Key key, String type, int scroll, int seconds, boolean needsView) {}

  /**
   * What the page needs to know after a ping. {@code tracked} is false when the buffer was full and
   * the ping was dropped. {@code bufferWasEmpty} tells the caller a flush needs scheduling.
   */
  record Result(
      int scroll,
      long seconds,
      boolean read,
      boolean bufferWasEmpty,
      boolean tracked,
      boolean needsViewNow) {}

  private static final long IDLE_EVICT_NANOS = 30L * 60 * 1_000_000_000L;

  private static final class Agg {
    final String type;
    boolean pinged;
    boolean removed;
    long lastPingAt;
    int sessionScroll;
    long sessionSeconds;
    int deltaScroll = -1;
    int deltaSeconds;
    boolean needsView;
    boolean viewRecorded;
    boolean dirty;
    boolean localRead;
    boolean confirmedRead;

    Agg(String type) {
      this.type = type;
    }
  }

  private final ConcurrentHashMap<Key, Agg> entries = new ConcurrentHashMap<>();
  private final AtomicInteger dirty = new AtomicInteger();
  private final int maxVisitors;
  private final int firstPingCap;

  ProgressBuffer(int maxVisitors, int firstPingCap) {
    this.maxVisitors = maxVisitors;
    this.firstPingCap = firstPingCap;
  }

  /**
   * Adds one ping. Active time is limited to what the clock allows: a visitor's first ping may
   * carry {@code firstPingCap} seconds, later ones at most the time since the previous ping plus
   * two seconds of slack, so a script cannot claim time that did not pass.
   */
  Result add(Key key, String type, int scroll, int seconds, long now) {
    while (true) {
      Agg a = entries.get(key);
      if (a == null) {
        if (entries.size() >= maxVisitors) {
          return new Result(scroll, 0, false, false, false, false);
        }
        a = entries.computeIfAbsent(key, k -> new Agg(type));
      }
      synchronized (a) {
        if (a.removed) {
          continue; // evicted between the lookup and the lock; start again with a fresh entry
        }
        int allowed;
        boolean needsViewNow = false;
        if (!a.pinged) {
          allowed = Math.min(seconds, firstPingCap);
          // A visitor whose view was already written needs nothing; anyone else gets it now.
          a.needsView = !a.viewRecorded;
          needsViewNow = a.needsView;
        } else {
          long elapsed = Math.max(0, (now - a.lastPingAt) / 1_000_000_000L);
          allowed = (int) Math.min(seconds, elapsed + 2);
        }
        a.pinged = true;
        a.lastPingAt = now;
        a.sessionScroll = Math.max(a.sessionScroll, scroll);
        a.sessionSeconds += allowed;
        a.deltaSeconds += allowed;
        a.deltaScroll = Math.max(a.deltaScroll, scroll);
        boolean wasEmpty = false;
        if (!a.dirty) {
          a.dirty = true;
          wasEmpty = dirty.getAndIncrement() == 0;
        }
        return new Result(
            a.sessionScroll,
            a.sessionSeconds,
            a.localRead || a.confirmedRead,
            wasEmpty,
            true,
            needsViewNow);
      }
    }
  }

  /**
   * Notes that this visitor's view is already in the database, so their first ping does not write
   * it again. Also keeps the entry for half an hour so the note is still there when the ping comes.
   */
  void viewWritten(Key key, String type, long now) {
    while (true) {
      Agg a = entries.get(key);
      if (a == null) {
        if (entries.size() >= maxVisitors) {
          return;
        }
        a = entries.computeIfAbsent(key, k -> new Agg(type));
      }
      synchronized (a) {
        if (a.removed) {
          continue;
        }
        a.viewRecorded = true;
        a.needsView = false;
        if (!a.pinged) {
          a.lastPingAt = now;
        }
        return;
      }
    }
  }

  /** Remembers that this session has read the article, so later pings are answered at once. */
  void markRead(Key key) {
    Agg a = entries.get(key);
    if (a != null) {
      synchronized (a) {
        a.localRead = true;
      }
    }
  }

  /** The database says this visitor has read it, whenever that happened. */
  void confirmRead(Key key) {
    Agg a = entries.get(key);
    if (a != null) {
      synchronized (a) {
        a.confirmedRead = true;
      }
    }
  }

  /** Takes everything unwritten and forgets visitors who have been quiet for half an hour. */
  List<Pending> drain(long now) {
    List<Pending> batch = new ArrayList<>();
    entries.forEach(
        (key, a) -> {
          synchronized (a) {
            if (a.dirty) {
              batch.add(
                  new Pending(
                      key, a.type, Math.max(a.deltaScroll, 0), a.deltaSeconds, a.needsView));
              a.deltaScroll = -1;
              a.deltaSeconds = 0;
              a.needsView = false;
              a.dirty = false;
              dirty.decrementAndGet();
            } else if (now - a.lastPingAt > IDLE_EVICT_NANOS) {
              a.removed = true;
              entries.remove(key, a);
            }
          }
        });
    return batch;
  }

  /** Puts a batch back after a failed write, so nothing is lost. */
  void restore(List<Pending> batch) {
    for (Pending p : batch) {
      while (true) {
        Agg a = entries.computeIfAbsent(p.key(), k -> new Agg(p.type()));
        synchronized (a) {
          if (a.removed) {
            continue;
          }
          a.pinged = true;
          a.deltaSeconds += p.seconds();
          a.deltaScroll = Math.max(a.deltaScroll, p.scroll());
          a.needsView |= p.needsView();
          if (!a.dirty) {
            a.dirty = true;
            dirty.incrementAndGet();
          }
          break;
        }
      }
    }
  }

  int unwritten() {
    return dirty.get();
  }

  int size() {
    return entries.size();
  }
}
