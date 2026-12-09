package com.zukx.features.engagement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zukx.features.engagement.service.AvatarTone;
import java.util.HashSet;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AvatarToneTest {
  @Test
  void isStableForTheSameAccount() {
    UUID account = UUID.fromString("ba6036ee-a23d-4409-8d0c-ac5806e8365f");
    assertEquals(AvatarTone.of(account), AvatarTone.of(UUID.fromString(account.toString())));
  }

  @Test
  void staysWithinTheSixTones() {
    for (int i = 0; i < 2_000; i++) {
      int tone = AvatarTone.of(UUID.randomUUID());
      assertTrue(tone >= 0 && tone < AvatarTone.COUNT, "Tone " + tone);
    }
  }

  @Test
  void spreadsAccountsAcrossEveryTone() {
    var seen = new HashSet<Integer>();
    for (int i = 0; i < 600; i++) {
      seen.add(AvatarTone.of(UUID.randomUUID()));
    }
    assertEquals(AvatarTone.COUNT, seen.size());
  }

  @Test
  void followsTheDocumentedFormula() {
    UUID account = new UUID(0L, 13L);
    assertEquals(13 % 6, AvatarTone.of(account));
  }
}
