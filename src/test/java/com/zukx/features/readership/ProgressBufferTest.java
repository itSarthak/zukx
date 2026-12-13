package com.zukx.features.readership;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zukx.features.readership.ProgressBuffer.Key;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ProgressBufferTest {
  private static final long SECOND = 1_000_000_000L;
  private final ProgressBuffer buffer = new ProgressBuffer(100, 15);
  private final Key key = new Key(UUID.randomUUID(), "a_" + UUID.randomUUID());

  @Test
  void aFirstPingIsCappedAtFifteenSeconds() {
    var result = buffer.add(key, "anon", 10, 60, 0);
    assertEquals(15, result.seconds());
    assertTrue(result.bufferWasEmpty());
    assertTrue(result.tracked());
  }

  @Test
  void laterPingsGrowAtMostWithTheClockPlusTwoSeconds() {
    buffer.add(key, "anon", 10, 10, 0);
    // Claiming a minute straight away is cut to the two seconds of slack.
    assertEquals(10 + 2, buffer.add(key, "anon", 10, 60, 0).seconds());
    // Thirty real seconds later, a full thirty counts.
    assertEquals(12 + 30, buffer.add(key, "anon", 10, 30, 30 * SECOND).seconds());
  }

  @Test
  void scrollOnlyRisesAndTimeOnlyAdds() {
    buffer.add(key, "anon", 80, 5, 0);
    var result = buffer.add(key, "anon", 20, 5, 10 * SECOND);
    assertEquals(80, result.scroll());
    assertEquals(10, result.seconds());
  }

  @Test
  void onlyTheFirstDirtyEntryReportsAnEmptyBuffer() {
    assertTrue(buffer.add(key, "anon", 1, 1, 0).bufferWasEmpty());
    assertFalse(buffer.add(key, "anon", 1, 1, SECOND).bufferWasEmpty());
    var other = new Key(UUID.randomUUID(), "a_" + UUID.randomUUID());
    assertFalse(buffer.add(other, "anon", 1, 1, SECOND).bufferWasEmpty());
    assertEquals(2, buffer.unwritten());
  }

  @Test
  void drainHandsOverTheDeltaOnceAndKeepsTheSession() {
    buffer.add(key, "anon", 40, 10, 0);
    buffer.add(key, "anon", 70, 5, 10 * SECOND);
    var batch = buffer.drain(10 * SECOND);
    assertEquals(1, batch.size());
    assertEquals(15, batch.get(0).seconds());
    assertEquals(70, batch.get(0).scroll());
    assertTrue(batch.get(0).needsView());
    assertEquals(0, buffer.unwritten());
    assertTrue(buffer.drain(11 * SECOND).isEmpty());
    // The session total survives the flush, so a read can still be recognised afterwards.
    var next = buffer.add(key, "anon", 70, 5, 20 * SECOND);
    assertEquals(20, next.seconds());
    var second = buffer.drain(20 * SECOND);
    assertEquals(5, second.get(0).seconds());
    assertFalse(second.get(0).needsView());
  }

  @Test
  void aFailedWriteIsPutBackWithoutLosingAnything() {
    buffer.add(key, "anon", 60, 10, 0);
    var batch = buffer.drain(0);
    buffer.add(key, "anon", 90, 3, 5 * SECOND); // more arrives while the write is failing
    buffer.restore(batch);
    var again = buffer.drain(6 * SECOND);
    assertEquals(1, again.size());
    assertEquals(13, again.get(0).seconds());
    assertEquals(90, again.get(0).scroll());
    assertTrue(again.get(0).needsView());
  }

  @Test
  void aVisitorWhoseViewWasNotWrittenAsksForItOnTheFirstPing() {
    var first = buffer.add(key, "anon", 10, 5, 0);
    assertTrue(first.needsViewNow());
    assertFalse(buffer.add(key, "anon", 10, 5, SECOND).needsViewNow());
  }

  @Test
  void aVisitorWhoseViewWasWrittenDoesNotAskAgain() {
    buffer.viewWritten(key, "anon", 0);
    assertEquals(0, buffer.unwritten()); // noting a view is not unwritten work
    var first = buffer.add(key, "anon", 10, 5, SECOND);
    assertFalse(first.needsViewNow());
    assertFalse(buffer.drain(SECOND).get(0).needsView());
  }

  @Test
  void aNotedViewSurvivesUntilTheFirstPingEvenIfItComesLate() {
    buffer.viewWritten(key, "anon", 0);
    buffer.drain(10 * 60 * SECOND); // ten minutes of other flushes go by
    assertFalse(buffer.add(key, "anon", 10, 5, 10 * 60 * SECOND).needsViewNow());
  }

  @Test
  void aReadIsRememberedForTheSession() {
    buffer.add(key, "anon", 100, 10, 0);
    assertFalse(buffer.add(key, "anon", 100, 1, SECOND).read());
    buffer.markRead(key);
    assertTrue(buffer.add(key, "anon", 100, 1, 2 * SECOND).read());
    var other = new Key(UUID.randomUUID(), "a_" + UUID.randomUUID());
    buffer.add(other, "anon", 100, 1, 0);
    buffer.confirmRead(other);
    assertTrue(buffer.add(other, "anon", 100, 1, SECOND).read());
  }

  @Test
  void quietVisitorsAreForgottenAfterHalfAnHourButNotTheDirtyOnes() {
    buffer.add(key, "anon", 10, 5, 0);
    buffer.drain(SECOND); // written; now idle
    assertEquals(1, buffer.size());
    buffer.drain(31 * 60 * SECOND);
    assertEquals(0, buffer.size());

    buffer.add(key, "anon", 10, 5, 0);
    buffer.drain(31 * 60 * SECOND); // dirty entries are written, not dropped
    assertEquals(1, buffer.size());
  }

  @Test
  void aFullBufferRefusesNewVisitorsButKeepsServingKnownOnes() {
    var small = new ProgressBuffer(1, 15);
    assertTrue(small.add(key, "anon", 10, 5, 0).tracked());
    var stranger = new Key(UUID.randomUUID(), "a_" + UUID.randomUUID());
    assertFalse(small.add(stranger, "anon", 10, 5, 0).tracked());
    assertTrue(small.add(key, "anon", 20, 5, SECOND).tracked());
  }
}
