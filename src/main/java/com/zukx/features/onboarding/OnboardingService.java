package com.zukx.features.onboarding;

import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.WebApplicationException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@ApplicationScoped
public class OnboardingService {
  private static final String PROFILE =
      """
      SELECT id, email, handle, first_name, last_name, referral_source,
             intended_use_codes, setup_step, sample_completed, bio, visibility_code,
             profile_image_asset_id, wall_cover_asset_id, live_activity_toasts
        FROM authors WHERE id = ?
      """;
  @Inject AgroalDataSource database;

  public Profile profile(UUID author) throws SQLException {
    try (var connection = database.getConnection()) {
      return read(connection, author, false);
    }
  }

  @Transactional
  public Profile save(UUID author, Step update) throws SQLException {
    if (update == null || update.step() < 1 || update.step() > 2) {
      throw new WebApplicationException(422);
    }

    try (var connection = database.getConnection()) {
      Profile current = read(connection, author, true);
      if (current.handle() != null || current.setupStep() < update.step()) {
        throw new WebApplicationException(409);
      }
      if (update.step() == 1) {
        saveDetails(connection, author, update);
      } else {
        saveUses(connection, author, update.intendedUseCodes());
      }
      return read(connection, author, false);
    }
  }

  public boolean isHandleAvailable(UUID author, String requested) throws SQLException {
    String normalized = requested == null ? "" : requested.strip().toLowerCase(Locale.ROOT);
    if (!normalized.matches("[a-z][a-z0-9-]{2,29}")) {
      throw new WebApplicationException(422);
    }

    try (var connection = database.getConnection()) {
      try (var statement =
          connection.prepareStatement("SELECT 1 FROM authors WHERE handle = ? AND id <> ?")) {
        statement.setString(1, normalized);
        statement.setObject(2, author);
        try (var row = statement.executeQuery()) {
          return !row.next();
        }
      }
    }
  }

  @Transactional
  public Profile claim(UUID author, String requested) throws SQLException {
    String normalized = requested == null ? "" : requested.strip().toLowerCase(Locale.ROOT);
    if (!normalized.matches("[a-z][a-z0-9-]{2,29}")) {
      throw new WebApplicationException(422);
    }

    try (var connection = database.getConnection()) {
      Profile existing = read(connection, author, true);
      if (normalized.equals(existing.handle())) {
        return existing;
      }
      if (existing.handle() != null
          || existing.setupStep() < 3
          || existing.firstName() == null
          || existing.firstName().isBlank()
          || existing.referralSource() == null
          || existing.referralSource().isBlank()) {
        throw new WebApplicationException(409);
      }

      try (var statement =
          connection.prepareStatement(
              "UPDATE authors SET handle = ?, setup_step = 4 WHERE id = ?")) {
        statement.setString(1, normalized);
        statement.setObject(2, author);
        statement.executeUpdate();
      } catch (SQLException failure) {
        if ("23505".equals(failure.getSQLState())) {
          throw new WebApplicationException(409);
        }
        throw failure;
      }
      return read(connection, author, false);
    }
  }

  @Transactional
  public Profile completeSample(UUID author) throws SQLException {
    try (var connection = database.getConnection()) {
      Profile current = read(connection, author, true);
      if (current.handle() == null || current.setupStep() < 4) {
        throw new WebApplicationException(409);
      }
      if (current.sampleCompleted()) {
        return current;
      }
      try (var statement =
          connection.prepareStatement(
              "UPDATE authors SET sample_completed = true, setup_step = 5 WHERE id = ?")) {
        statement.setObject(1, author);
        statement.executeUpdate();
      }
      return read(connection, author, false);
    }
  }

  private static void saveDetails(Connection connection, UUID author, Step details)
      throws SQLException {
    String first = validated(details.firstName(), 80, true);
    String last = validated(details.lastName(), 80, false);
    String referral = validated(details.referralSource(), 160, true);
    try (var statement =
        connection.prepareStatement(
            """
        UPDATE authors SET first_name = ?, last_name = ?, referral_source = ?, setup_step = greatest(setup_step, 2)
        WHERE id = ?
        """)) {
      statement.setString(1, first);
      statement.setString(2, last);
      statement.setString(3, referral);
      statement.setObject(4, author);
      statement.executeUpdate();
    }
  }

  private static void saveUses(Connection connection, UUID author, List<Integer> uses)
      throws SQLException {
    if (uses == null
        || uses.size() > 5
        || uses.stream().anyMatch(i -> i == null || i < 1 || i > 5)
        || uses.stream().distinct().count() != uses.size()) {
      throw new WebApplicationException(422);
    }
    var values = connection.createArrayOf("integer", uses.toArray());
    try (var statement =
        connection.prepareStatement(
            """
        UPDATE authors SET intended_use_codes = ?, setup_step = greatest(setup_step, 3) WHERE id = ?
        """)) {
      statement.setArray(1, values);
      statement.setObject(2, author);
      statement.executeUpdate();
    } finally {
      values.free();
    }
  }

  private static String validated(String submitted, int maxLength, boolean required) {
    String value = submitted == null ? "" : submitted.strip();
    if ((required && value.isEmpty()) || value.codePointCount(0, value.length()) > maxLength) {
      throw new WebApplicationException(422);
    }
    return value;
  }

  private static Profile read(Connection connection, UUID author, boolean lock)
      throws SQLException {
    try (var statement = connection.prepareStatement(PROFILE + (lock ? "FOR UPDATE" : ""))) {
      statement.setObject(1, author);
      try (var profile = statement.executeQuery()) {
        if (!profile.next()) {
          throw new WebApplicationException(404);
        }
        return new Profile(
            profile.getObject("id", UUID.class),
            profile.getString("email"),
            profile.getString("handle"),
            profile.getString("first_name"),
            profile.getString("last_name"),
            profile.getString("referral_source"),
            List.of((Integer[]) profile.getArray("intended_use_codes").getArray()),
            profile.getInt("setup_step"),
            profile.getBoolean("sample_completed"),
            profile.getString("bio"),
            profile.getInt("visibility_code") == 1 ? "public" : "private",
            profile.getObject("profile_image_asset_id", UUID.class),
            profile.getObject("wall_cover_asset_id", UUID.class),
            profile.getBoolean("live_activity_toasts"));
      }
    }
  }

  public record Step(
      int step,
      String firstName,
      String lastName,
      String referralSource,
      List<Integer> intendedUseCodes) {}

  public record Profile(
      UUID id,
      String email,
      String handle,
      String firstName,
      String lastName,
      String referralSource,
      List<Integer> intendedUseCodes,
      int setupStep,
      boolean sampleCompleted,
      String bio,
      String visibility,
      UUID profileImageAssetId,
      UUID wallCoverAssetId,
      boolean liveActivityToasts) {}
}
