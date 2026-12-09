package com.zukx.features.engagement.service;

import com.zukx.shared.http.CursorCodec.Position;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * Newest-first lists ordered by a sequence number reuse the shared signed cursor: the sequence
 * rides in the id slot, so every list gets the same tamper-proof, account-bound paging.
 */
final class SeqCursor {
  private SeqCursor() {}

  static Position of(long seq) {
    return new Position(OffsetDateTime.ofInstant(Instant.EPOCH, ZoneOffset.UTC), new UUID(0, seq));
  }

  static long seq(Position position) {
    return position.id().getLeastSignificantBits();
  }
}
