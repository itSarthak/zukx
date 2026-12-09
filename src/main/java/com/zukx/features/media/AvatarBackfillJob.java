package com.zukx.features.media;

import io.agroal.api.AgroalDataSource;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * One-off task: gives every account that has no profile picture one of the bundled illustrations,
 * the same as a new account gets at sign-up.
 *
 * <p>Off unless {@code ZUKX_AVATAR_BACKFILL} is {@code dry} (count and log only) or {@code on}. It
 * is safe to run again, resumes nothing it does not need to, and logs only counts. A Postgres
 * advisory lock keeps two instances from running it at once; no table is involved. Set the variable
 * back to {@code off} once the log says it is done.
 */
@ApplicationScoped
public class AvatarBackfillJob {
  private static final Logger LOG = Logger.getLogger(AvatarBackfillJob.class);
  private static final long LOCK_KEY = 7_141_001L;
  static final int PAGE = 100;

  @Inject AgroalDataSource database;
  @Inject DefaultAvatars avatars;

  @ConfigProperty(name = "zukx.avatars.backfill", defaultValue = "off")
  String mode;

  @ConfigProperty(name = "zukx.avatars.backfill.pause-ms", defaultValue = "200")
  long pauseMillis;

  /** {@code notAssigned}: the picture could not be stored, or the account got one meanwhile. */
  public record Result(long scanned, long assigned, long notAssigned) {}

  void onStart(@Observes StartupEvent event) {
    String value = mode == null ? "off" : mode.strip().toLowerCase();
    if (!value.equals("dry") && !value.equals("on")) {
      return;
    }
    // Off the startup thread, so the app is up and healthy while this runs.
    var thread = new Thread(() -> run(value.equals("dry")), "avatar-backfill");
    thread.setDaemon(true);
    thread.start();
  }

  /** Returns null when another instance holds the lock. */
  Result run(boolean dry) {
    try (var lock = database.getConnection();
        var acquire = lock.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
      acquire.setLong(1, LOCK_KEY);
      try (var row = acquire.executeQuery()) {
        row.next();
        if (!row.getBoolean(1)) {
          LOG.info("Avatar backfill: another instance is running it; skipping.");
          return null;
        }
      }
      try {
        return dry ? countOnly() : backfill();
      } finally {
        try (var release = lock.prepareStatement("SELECT pg_advisory_unlock(?)")) {
          release.setLong(1, LOCK_KEY);
          release.execute();
        }
      }
    } catch (Exception failure) {
      LOG.warn("Avatar backfill stopped: " + failure.getClass().getSimpleName());
      return null;
    }
  }

  private Result countOnly() throws SQLException {
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement(
                "SELECT count(*) FROM authors WHERE profile_image_asset_id IS NULL");
        var rows = query.executeQuery()) {
      rows.next();
      long waiting = rows.getLong(1);
      LOG.infof("Avatar backfill (dry run): would assign a picture to %d accounts.", waiting);
      return new Result(waiting, 0, 0);
    }
  }

  private Result backfill() throws SQLException, InterruptedException {
    long scanned = 0;
    long assigned = 0;
    long notAssigned = 0;
    UUID after = new UUID(0, 0);
    while (true) {
      List<UUID> batch = nextBatch(after, PAGE);
      if (batch.isEmpty()) {
        break;
      }
      Result result = process(batch);
      scanned += result.scanned();
      assigned += result.assigned();
      notAssigned += result.notAssigned();
      after = batch.get(batch.size() - 1);
      LOG.infof(
          "Avatar backfill: scanned=%d assigned=%d notAssigned=%d", scanned, assigned, notAssigned);
    }
    LOG.infof(
        "Avatar backfill done: scanned=%d assigned=%d notAssigned=%d",
        scanned, assigned, notAssigned);
    return new Result(scanned, assigned, notAssigned);
  }

  /** The next accounts without a picture, in id order, after {@code after}. */
  List<UUID> nextBatch(UUID after, int limit) throws SQLException {
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement(
                "SELECT id FROM authors WHERE profile_image_asset_id IS NULL AND id > ?"
                    + " ORDER BY id LIMIT ?")) {
      query.setObject(1, after);
      query.setInt(2, limit);
      var ids = new ArrayList<UUID>();
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          ids.add(rows.getObject(1, UUID.class));
        }
      }
      return ids;
    }
  }

  /** Assigns a picture to each account; one failure never stops the rest. */
  Result process(List<UUID> accounts) throws InterruptedException {
    long assigned = 0;
    long notAssigned = 0;
    for (UUID account : accounts) {
      if (avatars.assign(account)) {
        assigned++;
      } else {
        notAssigned++;
      }
      if (pauseMillis > 0) {
        Thread.sleep(pauseMillis);
      }
    }
    return new Result(accounts.size(), assigned, notAssigned);
  }
}
