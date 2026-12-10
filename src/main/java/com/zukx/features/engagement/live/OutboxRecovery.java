package com.zukx.features.engagement.live;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jboss.logging.Logger;

/**
 * The safety net behind the in-memory sender. It runs once shortly after startup (to pick up what a
 * crash or restart left behind), and again only when the sender reports a problem it cannot fix
 * itself: a full queue or a result that could not be saved. It never polls on a timer, so an idle
 * app sends no queries and a serverless database can sleep. A daily task deletes old finished rows.
 */
@ApplicationScoped
public class OutboxRecovery {
  private static final Logger LOG = Logger.getLogger(OutboxRecovery.class);
  private static final Duration LEASE = Duration.ofSeconds(60);
  private static final Duration PACE = Duration.ofMillis(100);
  private static final int MAX_PAGES = 20;

  @Inject RealtimeSettings settings;
  @Inject OutboxStore store;
  @Inject NotificationDispatcher dispatcher;

  private final AtomicBoolean queued = new AtomicBoolean();

  /** Schedules the startup sweep and the daily cleanup. */
  void start() {
    dispatcher.schedule(this::sweep, settings.sweepDelay());
    dispatcher.scheduleRepeating(this::cleanup, Duration.ofMinutes(5), Duration.ofHours(24));
  }

  /** Asks for one sweep soon. Requests made while one is already waiting are merged. */
  public void request(Duration delay) {
    if (queued.compareAndSet(false, true)
        && !dispatcher.schedule(
            () -> {
              queued.set(false);
              sweep();
            },
            delay)) {
      queued.set(false);
    }
  }

  /**
   * Expires stale rows, then leases due rows a page at a time and hands them to the sender, which
   * re-checks each before sending. Returns how many were handed over.
   */
  public int sweep() {
    int handed = 0;
    try {
      int expired = store.expirePendingOlderThan(settings.staleAfter());
      if (expired > 0) {
        LOG.infof("Expired %d live signals that waited too long", expired);
      }
      for (int page = 0; page < MAX_PAGES; page++) {
        int room = Math.min(settings.batchSize(), dispatcher.room());
        if (room <= 0) {
          request(Duration.ofSeconds(2));
          break;
        }
        var leased = store.claimDue(room, LEASE);
        if (leased.isEmpty()) {
          break;
        }
        var refused = new ArrayList<UUID>();
        for (var row : leased) {
          if (dispatcher.enqueueRecovered(row.notificationId(), row.attempts())) {
            handed++;
          } else {
            refused.add(row.notificationId());
          }
        }
        if (!refused.isEmpty()) {
          store.release(refused, Duration.ofSeconds(5));
          request(Duration.ofSeconds(5));
          break;
        }
        if (leased.size() < room) {
          break;
        }
        if (page == MAX_PAGES - 1) {
          request(Duration.ofSeconds(1));
        } else {
          pause();
        }
      }
    } catch (SQLException failure) {
      LOG.warnf("Live signal recovery could not reach the database (%s)", failure.getSQLState());
      request(Duration.ofMinutes(1));
    }
    if (handed > 0) {
      LOG.infof("Live signal recovery handed over %d pending signals", handed);
    }
    return handed;
  }

  void cleanup() {
    try {
      int removed = store.deleteFinished();
      if (removed > 0) {
        LOG.infof("Removed %d finished live signal rows", removed);
      }
    } catch (SQLException failure) {
      LOG.warnf("Live signal cleanup failed (%s)", failure.getSQLState());
    }
  }

  private static void pause() {
    try {
      Thread.sleep(PACE.toMillis());
    } catch (InterruptedException stopping) {
      Thread.currentThread().interrupt();
    }
  }
}
