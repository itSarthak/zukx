package com.zukx.features.engagement.live;

import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.TransactionPhase;
import jakarta.inject.Inject;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.jboss.logging.Logger;

/**
 * Sends the live signal for a notification right after its transaction commits, from this process,
 * so no separate worker or database poller is needed.
 *
 * <p>The request thread only puts a small record on a bounded queue. One sender thread batches the
 * records into a single provider request, records the result on the outbox row, and schedules a
 * retry in memory when the provider says no. The outbox row stays the durable record: if the queue
 * is full, a result cannot be saved, or the process dies, {@link OutboxRecovery} picks the row up
 * later. Nothing here ever holds a database connection while talking to the provider.
 *
 * <p>The signal is only a nudge (identifiers, no text). Losing one costs a late badge, never a
 * notification, because the inbox in the database is the source of truth.
 */
@ApplicationScoped
public class NotificationDispatcher {
  private static final Logger LOG = Logger.getLogger(NotificationDispatcher.class);
  private static final Duration DATABASE_RETRY = Duration.ofSeconds(15);

  private sealed interface Work permits Notify, Toast {}

  /** An outbox row to announce. {@code recheck} makes the sender verify it is still deliverable. */
  private record Notify(UUID id, UUID recipient, int failures, boolean recheck) implements Work {}

  /** Grouped article likes for an author who opted into live toasts. */
  private record Toast(UUID author, UUID post, int count) implements Work {}

  private record LikeKey(UUID author, UUID post) {}

  /** Counters for tests and logs. */
  public record Stats(long sent, long retried, long failedForGood, long dropped) {}

  @Inject RealtimeSettings settings;
  @Inject SignalPublisher publisher;
  @Inject OutboxStore store;
  @Inject OutboxRecovery recovery;

  private final AtomicLong sent = new AtomicLong();
  private final AtomicLong retried = new AtomicLong();
  private final AtomicLong failedForGood = new AtomicLong();
  private final AtomicLong dropped = new AtomicLong();
  private final Map<LikeKey, Integer> likes = new HashMap<>();
  private final AtomicBoolean likeFlushQueued = new AtomicBoolean();

  private volatile boolean running;
  private BlockingQueue<Work> queue;
  private ScheduledThreadPoolExecutor timer;
  private Thread sender;
  private CircuitBreaker breaker;
  private RetryPolicy retry;

  void onStart(@Observes StartupEvent event) {
    if (settings.broadcaster() == RealtimeSettings.Mode.OFF) {
      LOG.info("Live notification signals are off (zukx.realtime.broadcaster=off)");
      return;
    }
    List<Duration> delays = settings.retryDelays();
    if (delays.isEmpty() || delays.size() > 3) {
      throw new IllegalStateException(
          "zukx.realtime.retry-delays needs one to three waits: a row is tried at most four times");
    }
    try {
      publisher.send(List.of()); // builds the publisher now, so a bad URL or key stops startup
    } catch (SignalSendException neverForNothing) {
      throw new IllegalStateException(neverForNothing);
    }
    queue = new ArrayBlockingQueue<>(settings.queueCapacity());
    retry = new RetryPolicy(delays, 0.25, () -> ThreadLocalRandom.current().nextDouble());
    breaker =
        new CircuitBreaker(settings.breakerFailures(), settings.breakerOpen(), System::nanoTime);
    timer =
        new ScheduledThreadPoolExecutor(
            2, Thread.ofPlatform().daemon().name("zukx-signal-timer-", 0).factory());
    timer.setRemoveOnCancelPolicy(true);
    running = true;
    sender = Thread.ofPlatform().daemon().name("zukx-signal-sender").start(this::senderLoop);
    recovery.start();
    LOG.infof("Live notification signals on (broadcaster=%s)", settings.broadcaster());
  }

  void onStop(@Observes ShutdownEvent event) {
    running = false;
    if (sender != null) {
      sender.interrupt();
    }
    if (timer != null) {
      timer.shutdownNow();
    }
  }

  // --- entry points, called on the request thread after the transaction commits ---

  void onNotification(
      @Observes(during = TransactionPhase.AFTER_SUCCESS) NotificationCreated event) {
    if (!running) {
      return;
    }
    if (!queue.offer(new Notify(event.notificationId(), event.recipientId(), 0, false))) {
      overflow();
    }
  }

  void onLike(@Observes(during = TransactionPhase.AFTER_SUCCESS) LikeToast event) {
    if (!running) {
      return;
    }
    synchronized (likes) {
      likes.merge(new LikeKey(event.authorId(), event.postId()), 1, Integer::sum);
    }
    if (likeFlushQueued.compareAndSet(false, true)) {
      schedule(this::flushLikes, settings.likeWindow());
    }
  }

  // --- used by OutboxRecovery ---

  /** Queues a row the recovery sweep leased; false when the queue is full. */
  boolean enqueueRecovered(UUID id, int attempts) {
    return running && queue.offer(new Notify(id, null, attempts, true));
  }

  /** Free space in the queue. */
  int room() {
    return running ? queue.remainingCapacity() : 0;
  }

  /** Runs a task later on the timer; false when the dispatcher is not running. */
  boolean schedule(Runnable task, Duration delay) {
    if (!running) {
      return false;
    }
    try {
      timer.schedule(guarded(task), delay.toMillis(), TimeUnit.MILLISECONDS);
      return true;
    } catch (java.util.concurrent.RejectedExecutionException stopping) {
      return false;
    }
  }

  /** Runs a task now and then every {@code every}; a failure never cancels later runs. */
  void scheduleRepeating(Runnable task, Duration first, Duration every) {
    if (running) {
      timer.scheduleWithFixedDelay(
          guarded(task), first.toMillis(), every.toMillis(), TimeUnit.MILLISECONDS);
    }
  }

  public Stats stats() {
    return new Stats(sent.get(), retried.get(), failedForGood.get(), dropped.get());
  }

  // --- the sender ---

  private void senderLoop() {
    var batch = new ArrayList<Work>();
    while (running) {
      try {
        batch.clear();
        batch.add(queue.take());
        long deadline = System.nanoTime() + settings.batchWindow().toNanos();
        while (batch.size() < settings.batchSize()) {
          long left = deadline - System.nanoTime();
          Work next = left <= 0 ? null : queue.poll(left, TimeUnit.NANOSECONDS);
          if (next == null) {
            break;
          }
          batch.add(next);
        }
        process(batch);
      } catch (InterruptedException stopping) {
        Thread.currentThread().interrupt();
        return;
      } catch (RuntimeException unexpected) {
        // The loop must survive anything; the rows involved stay pending for the sweep.
        LOG.error("A live signal batch failed unexpectedly", unexpected);
      }
    }
  }

  private void process(List<Work> batch) {
    var notifies = new ArrayList<Notify>();
    var toasts = new ArrayList<Toast>();
    for (Work work : batch) {
      if (work instanceof Notify notify) {
        notifies.add(notify);
      } else if (work instanceof Toast toast) {
        toasts.add(toast);
      }
    }
    List<Notify> deliverable = recheck(notifies);
    if (deliverable.isEmpty() && toasts.isEmpty()) {
      return;
    }
    if (!breaker.allow()) {
      hold(deliverable);
      return;
    }
    var signals = new ArrayList<Signal>(deliverable.size() + toasts.size());
    for (Notify notify : deliverable) {
      signals.add(
          new Signal(
              Signal.topicFor(notify.recipient().toString()),
              Signal.INBOX_CHANGED,
              Map.of("notificationId", notify.id().toString())));
    }
    for (Toast toast : toasts) {
      signals.add(
          new Signal(
              Signal.topicFor(toast.author().toString()),
              Signal.ACTIVITY_LIKE,
              Map.of("postId", toast.post().toString(), "count", Integer.toString(toast.count()))));
    }
    try {
      publisher.send(signals);
      breaker.success();
      sent.addAndGet(signals.size());
      markPublished(deliverable);
    } catch (SignalSendException failure) {
      breaker.failure();
      // A late toast about a like is noise, so toasts are never retried.
      failed(deliverable, failure);
    }
  }

  /**
   * Retried and recovered rows are checked again: the comment may have been removed or the article
   * unpublished since. Fresh rows were validated by the write that created them.
   */
  private List<Notify> recheck(List<Notify> notifies) {
    var toCheck = new ArrayList<UUID>();
    for (Notify notify : notifies) {
      if (notify.recheck()) {
        toCheck.add(notify.id());
      }
    }
    if (toCheck.isEmpty()) {
      return notifies;
    }
    Map<UUID, OutboxStore.Target> targets;
    try {
      targets = store.targets(toCheck);
    } catch (SQLException failure) {
      LOG.warnf("Could not check %d queued signals (%s)", toCheck.size(), failure.getSQLState());
      recovery.request(DATABASE_RETRY);
      return List.of();
    }
    var deliverable = new ArrayList<Notify>(notifies.size());
    var skipped = new ArrayList<UUID>();
    for (Notify notify : notifies) {
      if (!notify.recheck()) {
        deliverable.add(notify);
        continue;
      }
      OutboxStore.Target target = targets.get(notify.id());
      if (target == null || !target.eligible()) {
        skipped.add(notify.id());
      } else {
        deliverable.add(new Notify(notify.id(), target.recipientId(), notify.failures(), false));
      }
    }
    if (!skipped.isEmpty()) {
      try {
        store.markSkipped(skipped, "ineligible");
      } catch (SQLException failure) {
        LOG.warnf("Could not skip %d signals (%s)", skipped.size(), failure.getSQLState());
        recovery.request(DATABASE_RETRY);
      }
    }
    return deliverable;
  }

  private void markPublished(List<Notify> delivered) {
    if (delivered.isEmpty()) {
      return;
    }
    try {
      store.markPublished(ids(delivered));
    } catch (SQLException failure) {
      // The row stays pending and would be sent again by a sweep, which is harmless.
      LOG.warnf("Could not record %d sent signals (%s)", delivered.size(), failure.getSQLState());
      recovery.request(DATABASE_RETRY);
    }
  }

  /** The breaker is open: keep the rows, without counting an attempt, until it may close. */
  private void hold(List<Notify> held) {
    if (held.isEmpty()) {
      return;
    }
    Duration wait = breaker.remaining().plusMillis(250);
    try {
      store.release(ids(held), wait);
    } catch (SQLException failure) {
      LOG.warnf("Could not hold %d signals (%s)", held.size(), failure.getSQLState());
    }
    var again = new ArrayList<Work>();
    for (Notify notify : held) {
      again.add(new Notify(notify.id(), notify.recipient(), notify.failures(), true));
    }
    if (!schedule(() -> requeue(again), wait)) {
      recovery.request(wait);
    }
  }

  private void failed(List<Notify> notifies, SignalSendException failure) {
    if (notifies.isEmpty()) {
      return;
    }
    var byFailures = new HashMap<Integer, List<Notify>>();
    for (Notify notify : notifies) {
      byFailures.computeIfAbsent(notify.failures(), key -> new ArrayList<>()).add(notify);
    }
    for (var group : byFailures.entrySet()) {
      int failures = group.getKey() + 1;
      List<Notify> items = group.getValue();
      RetryPolicy.Decision decision = retry.next(failures, failure.retryAfter());
      LOG.warnf(
          "Live signal not sent: code=%s count=%d attempt=%d final=%b",
          failure.code(), items.size(), failures, decision.last());
      try {
        store.retry(ids(items), failure.code(), decision.delay(), decision.last());
      } catch (SQLException unsaved) {
        LOG.warnf("Could not record a failed send (%s)", unsaved.getSQLState());
        recovery.request(DATABASE_RETRY);
        continue;
      }
      if (decision.last()) {
        failedForGood.addAndGet(items.size());
        continue;
      }
      retried.addAndGet(items.size());
      var again = new ArrayList<Work>();
      for (Notify notify : items) {
        again.add(new Notify(notify.id(), notify.recipient(), failures, true));
      }
      if (!schedule(() -> requeue(again), decision.delay())) {
        recovery.request(decision.delay());
      }
    }
  }

  private void requeue(List<Work> again) {
    for (Work work : again) {
      if (!queue.offer(work)) {
        overflow();
      }
    }
  }

  private void overflow() {
    dropped.incrementAndGet();
    // The row is still pending in the database, but it is not due until its grace window ends.
    // A sweep that runs earlier finds nothing and does not run again, so ask for one after it.
    recovery.request(settings.grace().plusSeconds(1));
  }

  private void flushLikes() {
    likeFlushQueued.set(false);
    Map<LikeKey, Integer> due;
    synchronized (likes) {
      due = new HashMap<>(likes);
      likes.clear();
    }
    for (var entry : due.entrySet()) {
      // Best effort: a full queue just drops a toast.
      queue.offer(new Toast(entry.getKey().author(), entry.getKey().post(), entry.getValue()));
    }
  }

  private static List<UUID> ids(List<Notify> notifies) {
    var ids = new ArrayList<UUID>(notifies.size());
    for (Notify notify : notifies) {
      ids.add(notify.id());
    }
    return ids;
  }

  private static Runnable guarded(Runnable task) {
    return () -> {
      try {
        task.run();
      } catch (RuntimeException failure) {
        LOG.error("A live signal task failed", failure);
      }
    };
  }
}
