package com.zukx.features.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zukx.support.OwnerApi;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

@QuarkusTest
class AvatarBackfillJobTest {
  @Inject AgroalDataSource database;
  @Inject AvatarBackfillJob job;

  @Test
  void givesAccountsWithoutAPictureOneAndLeavesTheRestAlone() throws Exception {
    UUID without = OwnerApi.author(database);
    UUID alsoWithout = OwnerApi.author(database);
    UUID with = OwnerApi.author(database);
    UUID existing = UUID.randomUUID();
    run(
        "INSERT INTO assets (id, owner_author_id, storage_key, mime_type, size_bytes)"
            + " VALUES (?, ?, 'minio/' || gen_random_uuid(), 'image/png', 1)",
        existing,
        with);
    run("UPDATE authors SET profile_image_asset_id = ? WHERE id = ?", existing, with);

    var result = job.process(List.of(without, alsoWithout, with));

    assertEquals(3, result.scanned());
    assertEquals(2, result.assigned());
    assertEquals(1, result.notAssigned(), "An account that already has a picture is not touched");
    assertNotNull(picture(without));
    assertNotNull(picture(alsoWithout));
    assertEquals(existing, picture(with));
  }

  @Test
  void runningTwiceAssignsNothingTheSecondTime() throws Exception {
    UUID account = OwnerApi.author(database);
    assertEquals(1, job.process(List.of(account)).assigned());
    UUID first = picture(account);
    assertEquals(0, job.process(List.of(account)).assigned());
    assertEquals(first, picture(account));
  }

  @Test
  void pagesThroughOnlyAccountsWithoutAPictureInIdOrder() throws Exception {
    UUID account = OwnerApi.author(database);
    var batch = job.nextBatch(new UUID(0, 0), 100000);
    assertTrue(batch.contains(account));
    // Postgres orders uuids by their bytes, which matches the canonical text form.
    var text = batch.stream().map(UUID::toString).toList();
    assertEquals(text.stream().sorted().toList(), text);
    job.process(List.of(account));
    assertTrue(!job.nextBatch(new UUID(0, 0), 100000).contains(account));
  }

  @Test
  void aDryRunWritesNothing() throws Exception {
    UUID account = OwnerApi.author(database);
    var result = job.run(true);
    assertNotNull(result);
    assertTrue(result.scanned() >= 1);
    assertEquals(0, result.assigned());
    assertNull(picture(account));
  }

  @Test
  void anotherInstanceHoldingTheLockMeansNoWorkIsDone() throws Exception {
    UUID account = OwnerApi.author(database);
    try (var other = database.getConnection();
        var hold = other.prepareStatement("SELECT pg_advisory_lock(7141001)")) {
      hold.execute();
      try {
        assertNull(job.run(false), "A second runner exits quietly");
        assertNull(picture(account));
      } finally {
        try (var release = other.prepareStatement("SELECT pg_advisory_unlock(7141001)")) {
          release.execute();
        }
      }
    }
  }

  private UUID picture(UUID account) throws Exception {
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement(
                "SELECT profile_image_asset_id FROM authors WHERE id = ?")) {
      query.setObject(1, account);
      try (var rows = query.executeQuery()) {
        rows.next();
        return rows.getObject(1, UUID.class);
      }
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
}
