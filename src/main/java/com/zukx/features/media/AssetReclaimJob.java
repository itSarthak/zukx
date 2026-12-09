package com.zukx.features.media;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.OffsetDateTime;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Removes uploads that were never attached to anything (an abandoned draft image, a replaced
 * avatar, a failed attach) once they are old enough that nobody can still be about to use them. It
 * runs inside the backend; there is no queue or table behind it.
 */
@ApplicationScoped
public class AssetReclaimJob {
  private static final Logger LOG = Logger.getLogger(AssetReclaimJob.class);
  static final int BATCH = 200;

  @Inject AssetCleanupService cleanup;

  @ConfigProperty(name = "zukx.assets.reclaim.enabled", defaultValue = "true")
  boolean enabled;

  @ConfigProperty(name = "zukx.assets.reclaim.min-age", defaultValue = "PT48H")
  Duration minAge;

  @Scheduled(
      every = "1h",
      delayed = "5m",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
      identity = "asset-reclaim")
  void run() {
    if (!enabled) {
      return;
    }
    try {
      int[] counts = reclaim(OffsetDateTime.now().minus(minAge));
      if (counts[0] > 0) {
        LOG.infof("Asset reclaim: removed %d of %d unreferenced uploads", counts[1], counts[0]);
      }
    } catch (Exception failure) {
      LOG.warn("Asset reclaim failed; it will retry next hour", failure);
    }
  }

  /** Returns {found, removed}. One failing asset never stops the rest. */
  int[] reclaim(OffsetDateTime olderThan) throws Exception {
    var ids = cleanup.unusedBefore(olderThan, BATCH);
    int removed = 0;
    for (var id : ids) {
      try {
        if (cleanup.reclaimIfUnused(id, olderThan)) {
          removed++;
        }
      } catch (Exception failure) {
        LOG.warnf("Could not reclaim an unused asset: %s", failure.getClass().getSimpleName());
      }
    }
    return new int[] {ids.size(), removed};
  }
}
