package com.zukx.features.media;

import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.List;
import java.util.UUID;
import org.jboss.logging.Logger;

/**
 * Gives a brand-new account a random illustrated profile picture.
 *
 * <p>The pictures are a fixed pool bundled in {@code resources/avatars} (see ATTRIBUTION.md there),
 * so signing in never depends on a third-party service. Each account gets its own copy as a normal
 * asset, which means replacing or removing it in Settings behaves exactly like any other image.
 */
@ApplicationScoped
public class DefaultAvatars {
  private static final Logger LOG = Logger.getLogger(DefaultAvatars.class);
  private static final String FOLDER = "/avatars/";
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final List<String> POOL = readPool();

  @Inject AssetService assets;
  @Inject AgroalDataSource database;

  /**
   * Picks a picture for {@code author} unless they already have one. Never throws: a missing avatar
   * must not stop anyone signing in, and they can add one in Settings. Returns whether a picture
   * was set.
   */
  public boolean assign(UUID author) {
    Path file = null;
    try {
      String name = POOL.get(RANDOM.nextInt(POOL.size()));
      file = Files.createTempFile("zukx-avatar", ".png");
      Files.write(file, bytes(name));
      var asset = assets.upload(author, file, "image/png");
      try (var connection = database.getConnection();
          var update =
              connection.prepareStatement(
                  "UPDATE authors SET profile_image_asset_id = ? WHERE id = ? AND profile_image_asset_id IS NULL")) {
        update.setObject(1, asset.id());
        update.setObject(2, author);
        return update.executeUpdate() == 1;
      }
    } catch (Exception failure) {
      LOG.warnf(failure, "Could not assign a default avatar to account %s", author);
      return false;
    } finally {
      if (file != null) {
        try {
          Files.deleteIfExists(file);
        } catch (IOException ignored) {
          // A leftover temp file is harmless.
        }
      }
    }
  }

  static List<String> poolNames() {
    return POOL;
  }

  static byte[] bytes(String name) throws IOException {
    return resource(name);
  }

  static byte[] attribution() throws IOException {
    return resource("ATTRIBUTION.md");
  }

  private static List<String> readPool() {
    try {
      var names =
          new String(resource("manifest.txt"), StandardCharsets.UTF_8)
              .lines()
              .map(String::strip)
              .filter(line -> !line.isEmpty())
              .toList();
      if (names.isEmpty()) {
        throw new IllegalStateException("The default avatar pool is empty");
      }
      return names;
    } catch (IOException failure) {
      throw new IllegalStateException("The default avatar pool is missing", failure);
    }
  }

  private static byte[] resource(String name) throws IOException {
    try (InputStream input = DefaultAvatars.class.getResourceAsStream(FOLDER + name)) {
      if (input == null) {
        throw new IOException("Missing bundled avatar resource " + name);
      }
      return input.readAllBytes();
    }
  }
}
