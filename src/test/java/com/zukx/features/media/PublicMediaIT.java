package com.zukx.features.media;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zukx.support.OwnerApi;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@QuarkusTest
class PublicMediaIT {
  @Inject AgroalDataSource database;
  @Inject MinioStorage minio;
  @Inject AssetCleanupService cleanup;
  @TestHTTPResource URI base;
  @TempDir java.nio.file.Path temporary;

  @Test
  void servesAnyNonPrivateAccountsProfileImageButNothingElseOfAHandlelessReader() throws Exception {
    UUID reader = UUID.randomUUID();
    UUID photo = UUID.randomUUID();
    UUID other = UUID.randomUUID();
    byte[] png =
        Base64.getDecoder()
            .decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAO+jRZkAAAAASUVORK5CYII=");
    var file = Files.write(temporary.resolve("reader.png"), png);
    minio.store(photo.toString(), file, "image/png");
    minio.store(other.toString(), file, "image/png");
    try (var connection = database.getConnection();
        var statement = connection.createStatement();
        var http = HttpClient.newHttpClient()) {
      // Real readers have no handle: only an email and a Google subject.
      statement.executeUpdate(
          "INSERT INTO authors (id, email, google_subject) VALUES ('%s', '%s@example.test', 'reader-%s')"
              .formatted(reader, reader, reader));
      for (UUID asset : new UUID[] {photo, other}) {
        statement.executeUpdate(
            "INSERT INTO assets (id, owner_author_id, storage_key, mime_type, size_bytes) "
                + "VALUES ('%s', '%s', 'minio/%s', 'image/png', %d)"
                    .formatted(asset, reader, asset, png.length));
      }
      statement.executeUpdate(
          "UPDATE authors SET profile_image_asset_id = '%s' WHERE id = '%s'"
              .formatted(photo, reader));
      var profile =
          HttpRequest.newBuilder(base.resolve("/api/v1/reader/media/" + photo + "/content"))
              .build();
      var unrelated =
          HttpRequest.newBuilder(base.resolve("/api/v1/reader/media/" + other + "/content"))
              .build();
      assertEquals(200, http.send(profile, BodyHandlers.discarding()).statusCode());
      // Only the profile image is public for an account without a wall.
      assertEquals(404, http.send(unrelated, BodyHandlers.discarding()).statusCode());
      statement.executeUpdate("UPDATE authors SET visibility_code = 2 WHERE id = '" + reader + "'");
      assertEquals(404, http.send(profile, BodyHandlers.discarding()).statusCode());
      statement.executeUpdate("UPDATE authors SET visibility_code = 1 WHERE id = '" + reader + "'");
      assertEquals(200, http.send(profile, BodyHandlers.discarding()).statusCode());
    } finally {
      minio.remove(photo.toString());
      minio.remove(other.toString());
    }
  }

  @Test
  void requiresAnEligibleReferenceAndRevokesReadsWhenTheAuthorGoesPrivate() throws Exception {
    UUID author = OwnerApi.author(database);
    UUID asset = UUID.randomUUID();
    byte[] png =
        Base64.getDecoder()
            .decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAO+jRZkAAAAASUVORK5CYII=");
    var file = Files.write(temporary.resolve("image.png"), png);
    minio.store(asset.toString(), file, "image/png");
    try (var connection = database.getConnection();
        var statement = connection.createStatement();
        var http = HttpClient.newHttpClient()) {
      statement.executeUpdate(
          "INSERT INTO assets (id, owner_author_id, storage_key, mime_type, size_bytes) "
              + "VALUES ('%s', '%s', 'minio/%s', 'image/png', %d)"
                  .formatted(asset, author, asset, png.length));
      var request =
          HttpRequest.newBuilder(base.resolve("/api/v1/reader/media/" + asset + "/content"))
              .build();
      assertEquals(404, http.send(request, BodyHandlers.discarding()).statusCode());
      statement.executeUpdate(
          "UPDATE authors SET profile_image_asset_id = '%s' WHERE id = '%s'"
              .formatted(asset, author));
      var image = http.send(request, BodyHandlers.ofByteArray());
      assertEquals(200, image.statusCode());
      assertArrayEquals(png, image.body());
      assertEquals("no-store", image.headers().firstValue("Cache-Control").orElseThrow());
      assertEquals(false, image.headers().firstValue("Location").isPresent());
      statement.executeUpdate("UPDATE authors SET visibility_code = 2 WHERE id = '" + author + "'");
      assertEquals(404, http.send(request, BodyHandlers.discarding()).statusCode());
      assertFalse(cleanup.reclaimIfUnused(asset, OffsetDateTime.now()));
      statement.executeUpdate("UPDATE authors SET visibility_code = 1 WHERE id = '" + author + "'");
      assertEquals(200, http.send(request, BodyHandlers.discarding()).statusCode());
      statement.executeUpdate(
          "UPDATE authors SET profile_image_asset_id = null, wall_cover_asset_id = '%s' WHERE id = '%s'"
              .formatted(asset, author));
      assertEquals(200, http.send(request, BodyHandlers.discarding()).statusCode());
      UUID post = UUID.randomUUID();
      statement.execute(
          """
          UPDATE authors SET wall_cover_asset_id = null WHERE id = '%1$s';
          INSERT INTO posts (id, author_id, slug, first_published_at) VALUES ('%2$s', '%1$s', 'media-post', now());
          INSERT INTO post_slug_claims VALUES ('%1$s', 'media-post', '%2$s');
          INSERT INTO working_drafts (post_id, author_id) VALUES ('%2$s', '%1$s');
          INSERT INTO draft_assets VALUES ('%2$s', '%1$s', '%3$s');
          INSERT INTO publications (post_id, author_id, source_revision, title, description, blocks, summary,
              cover_asset_id, reader_theme_code, wide, content_format_version)
          VALUES ('%2$s', '%1$s', 1, 'Post', 'Description', '[{"id":"text","type":"text","text":"Post"}]',
              'Excerpt', '%3$s', 2, false, 1);
          """
              .formatted(author, post, asset));
      assertEquals(200, http.send(request, BodyHandlers.discarding()).statusCode());
      statement.execute(
          """
          UPDATE publications SET cover_asset_id = null WHERE post_id = '%2$s';
          INSERT INTO publication_assets VALUES ('%2$s', '%1$s', '%3$s');
          """
              .formatted(author, post, asset));
      assertEquals(200, http.send(request, BodyHandlers.discarding()).statusCode());
      statement.executeUpdate("DELETE FROM draft_assets WHERE post_id = '" + post + "'");
      assertFalse(cleanup.reclaimIfUnused(asset, OffsetDateTime.now()));
      statement.executeUpdate(
          "INSERT INTO draft_assets VALUES ('%s', '%s', '%s')".formatted(post, author, asset));
      statement.executeUpdate("DELETE FROM publications WHERE post_id = '" + post + "'");
      assertEquals(404, http.send(request, BodyHandlers.discarding()).statusCode());
      assertFalse(cleanup.reclaimIfUnused(asset, OffsetDateTime.now()));
      statement.executeUpdate("DELETE FROM draft_assets WHERE post_id = '" + post + "'");
      assertFalse(cleanup.reclaimIfUnused(asset, OffsetDateTime.now().minusDays(1)));
      assertTrue(cleanup.reclaimIfUnused(asset, OffsetDateTime.now()));
    } finally {
      minio.remove(asset.toString());
    }
  }
}
