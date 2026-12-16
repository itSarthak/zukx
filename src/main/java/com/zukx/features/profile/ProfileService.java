package com.zukx.features.profile;

import com.fasterxml.jackson.databind.JsonNode;
import com.zukx.features.onboarding.OnboardingService;
import com.zukx.features.onboarding.OnboardingService.Profile;
import com.zukx.features.readership.ReadershipCaches;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.WebApplicationException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

@ApplicationScoped
public class ProfileService {
  @Inject AgroalDataSource database;
  @Inject OnboardingService onboarding;
  @Inject ReadershipCaches readership;

  @Transactional(rollbackOn = SQLException.class)
  public Profile update(UUID author, JsonNode request) throws SQLException {
    if (request == null || !request.isObject()) {
      throw new WebApplicationException(422);
    }
    JsonNode bioField = request.get("bio");
    if (bioField != null && !bioField.isTextual()) {
      throw new WebApplicationException(422);
    }
    String bio = bioField == null ? "" : bioField.textValue().strip();
    if (bio.codePointCount(0, bio.length()) > 1500 || bio.indexOf(0) >= 0) {
      throw new WebApplicationException(422);
    }
    JsonNode imageField = request.get("profileImageAssetId");
    JsonNode coverField = request.get("wallCoverAssetId");
    JsonNode toastsField = request.get("liveActivityToasts");
    if (toastsField != null && !toastsField.isBoolean()) {
      throw new WebApplicationException(422);
    }
    UUID image = assetId(imageField);
    UUID cover = assetId(coverField);

    try (var connection = database.getConnection();
        var statement =
            connection.prepareStatement(
                """
            UPDATE authors SET
                bio = CASE WHEN ? THEN ? ELSE bio END,
                profile_image_asset_id = CASE WHEN ? THEN ? ELSE profile_image_asset_id END,
                wall_cover_asset_id = CASE WHEN ? THEN ? ELSE wall_cover_asset_id END,
                live_activity_toasts = CASE WHEN ? THEN ? ELSE live_activity_toasts END
            WHERE id = ?
            """)) {
      requireOwnedImages(connection, author, image, cover);
      statement.setBoolean(1, bioField != null);
      statement.setString(2, bio);
      statement.setBoolean(3, imageField != null);
      statement.setObject(4, image);
      statement.setBoolean(5, coverField != null);
      statement.setObject(6, cover);
      statement.setBoolean(7, toastsField != null);
      statement.setBoolean(8, toastsField != null && toastsField.booleanValue());
      statement.setObject(9, author);
      if (statement.executeUpdate() == 0) {
        throw new WebApplicationException(404);
      }
    }
    return onboarding.profile(author);
  }

  @Transactional(rollbackOn = SQLException.class)
  public Profile visibility(UUID author, Visibility request) throws SQLException {
    String visibility = request == null ? null : request.visibility();
    if (!"public".equals(visibility) && !"private".equals(visibility)) {
      throw new WebApplicationException(422);
    }
    try (var connection = database.getConnection();
        var statement =
            connection.prepareStatement("UPDATE authors SET visibility_code = ? WHERE id = ?")) {
      statement.setInt(1, "public".equals(visibility) ? 1 : 2);
      statement.setObject(2, author);
      if (statement.executeUpdate() == 0) {
        throw new WebApplicationException(404);
      }
    }
    // Every article by this author changes whether it may be viewed or read.
    readership.invalidateAllGatesAfterCommit();
    return onboarding.profile(author);
  }

  private static UUID assetId(JsonNode field) {
    if (field == null || field.isNull()) {
      return null;
    }
    String value = field.asText();
    if (!value.matches("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")) {
      throw new WebApplicationException(422);
    }
    return UUID.fromString(value);
  }

  private static void requireOwnedImages(Connection connection, UUID author, UUID image, UUID cover)
      throws SQLException {
    try (var statement =
        connection.prepareStatement(
            "SELECT id FROM assets WHERE owner_author_id = ? AND id IN (?, ?) ORDER BY id FOR KEY SHARE")) {
      statement.setObject(1, author);
      statement.setObject(2, image);
      statement.setObject(3, cover);
      try (var rows = statement.executeQuery()) {
        boolean foundImage = image == null;
        boolean foundCover = cover == null;
        while (rows.next()) {
          UUID id = rows.getObject("id", UUID.class);
          foundImage |= id.equals(image);
          foundCover |= id.equals(cover);
        }
        if (!foundImage || !foundCover) {
          throw new WebApplicationException(422);
        }
      }
    }
  }

  public record Visibility(String visibility) {}
}
