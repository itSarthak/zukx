package com.zukx.features.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import org.junit.jupiter.api.Test;

/** The bundled default-avatar pool must be real, valid, varied, and credited. */
class DefaultAvatarsTest {
  @Test
  void everyBundledAvatarIsAValidPngAndThePoolIsBigEnoughToFeelRandom() throws IOException {
    var names = DefaultAvatars.poolNames();
    assertTrue(names.size() >= 40, "A pool this small would make new readers look identical");
    assertEquals(names.size(), new HashSet<>(names).size(), "No duplicate entries");
    for (String name : names) {
      Path file = Files.createTempFile("avatar", ".png");
      try {
        Files.write(file, DefaultAvatars.bytes(name));
        assertTrue(ImageValidation.requireImage(file, "image/png") > 0, name);
      } finally {
        Files.deleteIfExists(file);
      }
    }
  }

  @Test
  void bothStylesAreRepresentedAndTheCreditShips() throws IOException {
    var names = DefaultAvatars.poolNames();
    assertTrue(names.stream().anyMatch(n -> n.startsWith("lorelei-")));
    assertTrue(names.stream().anyMatch(n -> n.startsWith("adventurer-")));
    String credit =
        new String(DefaultAvatars.attribution(), java.nio.charset.StandardCharsets.UTF_8);
    assertTrue(credit.contains("Lisa Wischofsky"));
    assertTrue(credit.contains("CC BY 4.0"), "Adventurer requires attribution");
  }
}
