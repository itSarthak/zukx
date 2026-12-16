package com.zukx.features.readership;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.transaction.Status;
import jakarta.transaction.Synchronization;
import jakarta.transaction.TransactionSynchronizationRegistry;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

@Singleton
public class ReadershipCaches {
  private static final long SECOND = 1_000_000_000L;

  record Gate(UUID author, int readSeconds) {}

  record Counts(long views, long reads) {}

  final TtlCache<UUID, Gate> gates = new TtlCache<>(5_000, System::nanoTime);
  final TtlCache<UUID, Counts> counts = new TtlCache<>(5_000, System::nanoTime);

  @Inject TransactionSynchronizationRegistry transactions;

  static long gateLifetime(Gate gate) {
    return 60 * SECOND;
  }

  static long countsLifetime(Counts counts) {
    return 30 * SECOND;
  }

  public void invalidateGateAfterCommit(UUID post) {
    afterCommit(() -> gates.removeAll(List.of(post)));
  }

  /** For a change that can take many articles offline at once, such as an author going private. */
  public void invalidateAllGatesAfterCommit() {
    afterCommit(gates::clear);
  }

  void invalidateCountsAfterCommit(Collection<UUID> posts) {
    if (!posts.isEmpty()) {
      afterCommit(() -> counts.removeAll(posts));
    }
  }

  private void afterCommit(Runnable invalidate) {
    transactions.registerInterposedSynchronization(
        new Synchronization() {
          @Override
          public void beforeCompletion() {}

          @Override
          public void afterCompletion(int status) {
            if (status == Status.STATUS_COMMITTED) {
              invalidate.run();
            }
          }
        });
  }
}
