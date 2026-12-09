package com.zukx.features.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zukx.support.OwnerApi;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.nio.file.Files;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.Test;

@QuarkusTest
class AssetReclaimJobTest {
  private static final byte[] PNG =
      Base64.getDecoder()
          .decode(
              "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZkAAAAASUVORK5CYII=");
  @Inject AgroalDataSource database;
  @Inject AssetService assets;
  @Inject AssetReclaimJob job;

  @Test
  void removesOldUnreferencedUploadsAndKeepsEverythingElse() throws Exception {
    UUID owner = OwnerApi.author(database);
    UUID abandoned = stored(owner, 3);
    UUID attached = stored(owner, 3);
    UUID recent = stored(owner, 0);
    run("UPDATE authors SET profile_image_asset_id = ? WHERE id = ?", attached, owner);

    var counts = job.reclaim(OffsetDateTime.now().minusHours(48));

    assertTrue(counts[1] >= 1);
    assertEquals(0, rows(abandoned), "An old upload nothing refers to is removed");
    assertEquals(1, rows(attached), "A profile picture is kept");
    assertEquals(1, rows(recent), "A recent upload may still be about to be used");
  }

  @Test
  void runningAgainChangesNothing() throws Exception {
    UUID owner = OwnerApi.author(database);
    UUID kept = stored(owner, 0);
    job.reclaim(OffsetDateTime.now().minusHours(48));
    job.reclaim(OffsetDateTime.now().minusHours(48));
    assertEquals(1, rows(kept));
  }

  private UUID stored(UUID owner, int ageDays) throws Exception {
    var file = Files.createTempFile("reclaim", ".png");
    try {
      Files.write(file, PNG);
      UUID id = assets.upload(owner, file, "image/png").id();
      if (ageDays > 0) {
        run(
            "UPDATE assets SET created_at = now() - make_interval(days => ?) WHERE id = ?",
            ageDays,
            id);
      }
      return id;
    } finally {
      Files.deleteIfExists(file);
    }
  }

  private void run(String sql, Object... inputs) throws Exception {
    try (var connection = database.getConnection();
        var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < inputs.length; i++) {
        statement.setObject(i + 1, inputs[i]);
      }
      statement.executeUpdate();
    }
  }

  private long rows(UUID id) throws Exception {
    try (var connection = database.getConnection();
        var query = connection.prepareStatement("SELECT count(*) FROM assets WHERE id = ?")) {
      query.setObject(1, id);
      try (var rows = query.executeQuery()) {
        rows.next();
        return rows.getLong(1);
      }
    }
  }
}
