package com.zukx.features.readership;

import com.zukx.features.readership.ProgressBuffer.Key;
import com.zukx.features.readership.ProgressBuffer.Pending;
import com.zukx.features.readership.ReadershipQueries.Written;
import io.agroal.api.AgroalDataSource;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Holds reading progress in memory and writes it to the database in batches, at moments chosen so
 * the database is not woken just for this.
 *
 * <p>A batch is written when the database is already awake: the next view write carries it along
 * ("piggyback") if the last flush was at least {@code piggyback-after} ago. If nothing else touches
 * the database, one flush runs {@code fallback} after the first buffered ping, and another when the
 * process stops. Nothing polls the database on a timer. The timer is armed by data arriving, as in
 * the notification sender.
 *
 * <p>Progress is analytics, not money: a crash can lose what was buffered since the last flush,
 * never a notification, a view or a published article.
 */
@ApplicationScoped
public class ReadershipBuffer {
  private static final Logger LOG = Logger.getLogger(ReadershipBuffer.class);
  private static final int READ_SCROLL_PERCENT = 75;

  @Inject AgroalDataSource database;
  @Inject ReadershipQueries queries;
  @Inject ReadershipCaches caches;

  @ConfigProperty(name = "zukx.readership.flush.piggyback-after", defaultValue = "PT2M")
  Duration piggybackAfter;

  @ConfigProperty(name = "zukx.readership.flush.fallback", defaultValue = "PT30M")
  Duration fallback;

  @ConfigProperty(name = "zukx.readership.buffer.flush-at", defaultValue = "2000")
  int flushAt;

  @ConfigProperty(name = "zukx.readership.buffer.max-visitors", defaultValue = "50000")
  int maxVisitors;

  private ProgressBuffer buffer;
  private volatile LongSupplier clock = System::nanoTime;
  private volatile long lastFlushAt;
  private final ReentrantLock flushing = new ReentrantLock();
  private final AtomicBoolean fallbackQueued = new AtomicBoolean();
  private final AtomicBoolean sizeFlushQueued = new AtomicBoolean();
  private ScheduledThreadPoolExecutor timer;
  private volatile ScheduledFuture<?> pendingFallback;

  @PostConstruct
  void init() {
    buffer = new ProgressBuffer(maxVisitors, ReadershipService.FIRST_PING_SECONDS);
    lastFlushAt = clock.getAsLong();
  }

  void onStart(@Observes StartupEvent event) {
    timer =
        new ScheduledThreadPoolExecutor(
            1, Thread.ofPlatform().daemon().name("zukx-readership-flush-", 0).factory());
    timer.setRemoveOnCancelPolicy(true);
  }

  void onStop(@Observes ShutdownEvent event) {
    if (timer != null) {
      timer.shutdownNow();
    }
    try {
      int written = flushNow();
      if (written > 0) {
        LOG.infof("Wrote %d buffered reading records on shutdown", written);
      }
    } catch (Exception failure) {
      LOG.warn("Could not write buffered reading progress on shutdown", failure);
    }
  }

  // --- used by ReadershipService on the request path: memory only, no database ---

  ProgressBuffer.Result record(UUID post, String visitor, String type, int scroll, int seconds) {
    var result = buffer.add(new Key(post, visitor), type, scroll, seconds, clock.getAsLong());
    if (result.bufferWasEmpty()) {
      armFallback();
    }
    if (buffer.unwritten() >= flushAt
        && sizeFlushQueued.compareAndSet(false, true)
        && timer != null) {
      timer.execute(
          () -> {
            try {
              flushNow();
            } catch (Exception failure) {
              LOG.warn("Could not write buffered reading progress", failure);
            } finally {
              sizeFlushQueued.set(false);
            }
          });
    }
    return result;
  }

  /** This visitor's view row is in the database; their first ping need not write it. */
  void viewed(UUID post, String visitor, String type) {
    buffer.viewWritten(new Key(post, visitor), type, clock.getAsLong());
  }

  void markRead(UUID post, String visitor) {
    buffer.markRead(new Key(post, visitor));
  }

  // --- flushing ---

  /** Carries the buffer along with a database write that is happening anyway, if it is due. */
  void flushIfDue(Connection connection) {
    if (buffer.unwritten() == 0 || clock.getAsLong() - lastFlushAt < piggybackAfter.toNanos()) {
      return;
    }
    flushInside(connection);
  }

  /** As {@link #flushIfDue}, but whenever anything is buffered. Used before merging a guest. */
  void flushNowInside(Connection connection) {
    if (buffer.unwritten() > 0) {
      flushInside(connection);
    }
  }

  /**
   * Writes inside the caller's transaction. A savepoint keeps a failed batch from spoiling the
   * caller's own write; the batch goes back in the buffer for the next attempt.
   */
  private void flushInside(Connection connection) {
    if (!flushing.tryLock()) {
      return;
    }
    Savepoint savepoint = null;
    try {
      savepoint = connection.setSavepoint();
      flushBatch(connection);
    } catch (SQLException | RuntimeException failure) {
      LOG.warn("Could not write buffered reading progress alongside a view; will retry", failure);
      try {
        if (savepoint != null) {
          connection.rollback(savepoint);
        }
      } catch (SQLException ignored) {
        // the caller's transaction is unusable now; its own commit will report that
      }
    } finally {
      flushing.unlock();
    }
  }

  /** Writes everything buffered, in its own transaction. Returns how many visitors were written. */
  public int flushNow() throws SQLException {
    if (!flushing.tryLock()) {
      return 0;
    }
    try (var connection = database.getConnection()) {
      connection.setAutoCommit(false);
      try {
        int written = flushBatch(connection);
        connection.commit();
        return written;
      } catch (SQLException | RuntimeException failure) {
        connection.rollback();
        if (failure instanceof SQLException sql
            && sql.getSQLState() != null
            && sql.getSQLState().startsWith("23")) {
          // An article in the batch no longer exists (or a constraint failed). Find out which.
          return isolate();
        }
        throw failure;
      }
    } finally {
      flushing.unlock();
    }
  }

  /** Drains and writes the buffer; on failure the batch is put back. Caller holds the lock. */
  private int flushBatch(Connection connection) throws SQLException {
    List<Pending> batch = buffer.drain(clock.getAsLong());
    if (batch.isEmpty()) {
      return 0;
    }
    try {
      write(connection, batch);
      lastFlushAt = clock.getAsLong();
      return batch.size();
    } catch (SQLException | RuntimeException failure) {
      buffer.restore(batch);
      throw failure;
    }
  }

  private void write(Connection connection, List<Pending> batch) throws SQLException {
    // Visitors who read must also have viewed. Added first so the counter is exact.
    List<Pending> needViews = batch.stream().filter(Pending::needsView).toList();
    if (!needViews.isEmpty()) {
      queries.bumpStats(connection, "unique_views", queries.ensureViews(connection, needViews));
    }
    List<Written> written = queries.writeProgress(connection, batch);

    Map<UUID, Double> threshold = new HashMap<>();
    List<Key> toFlip = new ArrayList<>();
    for (Written row : written) {
      Key key = new Key(row.post(), row.visitor());
      if (row.read()) {
        buffer.confirmRead(key);
      } else if (row.scroll() >= READ_SCROLL_PERCENT) {
        double needed =
            threshold.computeIfAbsent(
                row.post(),
                post -> {
                  try {
                    return caches.words.get(
                            post,
                            id -> queries.wordCount(connection, id),
                            ReadershipCaches::wordsLifetime)
                        / ReadershipService.WORDS_PER_MINUTE
                        * 60
                        * ReadershipService.READ_TIME_SHARE;
                  } catch (SQLException failure) {
                    throw new IllegalStateException(failure);
                  }
                });
        if (row.seconds() >= needed) {
          toFlip.add(key);
        }
      }
    }
    if (!toFlip.isEmpty()) {
      queries.bumpStats(connection, "reads", queries.markReads(connection, toFlip));
      toFlip.forEach(buffer::confirmRead);
    }
    Set<UUID> touched = batch.stream().map(p -> p.key().post()).collect(Collectors.toSet());
    caches.counts.removeAll(touched);
  }

  /** Writes each article separately so one bad article cannot hold the rest back. */
  private int isolate() throws SQLException {
    List<Pending> batch = buffer.drain(clock.getAsLong());
    Map<UUID, List<Pending>> byPost =
        batch.stream().collect(Collectors.groupingBy(p -> p.key().post()));
    int written = 0;
    for (var entry : byPost.entrySet()) {
      try (var connection = database.getConnection()) {
        connection.setAutoCommit(false);
        try {
          write(connection, entry.getValue());
          connection.commit();
          written += entry.getValue().size();
        } catch (SQLException | RuntimeException failure) {
          connection.rollback();
          if (failure instanceof SQLException sql
              && sql.getSQLState() != null
              && sql.getSQLState().startsWith("23")) {
            LOG.warnf(
                "Dropping reading progress for article %s: %s", entry.getKey(), sql.getMessage());
          } else {
            buffer.restore(entry.getValue());
            throw failure;
          }
        }
      }
    }
    lastFlushAt = clock.getAsLong();
    return written;
  }

  // --- the fallback: one flush, armed by data arriving, never a poll ---

  private void armFallback() {
    if (timer == null || !fallbackQueued.compareAndSet(false, true)) {
      return;
    }
    pendingFallback =
        timer.schedule(
            () -> {
              fallbackQueued.set(false);
              try {
                flushNow();
              } catch (Exception failure) {
                LOG.warn("Could not write buffered reading progress", failure);
              }
              if (buffer.unwritten() > 0) {
                armFallback();
              }
            },
            fallback.toMillis(),
            TimeUnit.MILLISECONDS);
  }

  // --- test seams ---

  void useClock(LongSupplier replacement) {
    this.clock = replacement;
    this.lastFlushAt = replacement.getAsLong();
  }

  int unwritten() {
    return buffer.unwritten();
  }

  /** Replaces the fallback delay and drops any fallback already armed (tests only). */
  void useFallback(Duration delay) {
    this.fallback = delay;
    ScheduledFuture<?> armed = pendingFallback;
    if (armed != null) {
      armed.cancel(false);
    }
    fallbackQueued.set(false);
  }
}
