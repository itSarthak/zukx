package com.zukx.features.mcp.auth;

import com.zukx.shared.http.ApiErrorMapper;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.WebApplicationException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Issues, lists and revokes an author's personal access tokens. */
@ApplicationScoped
public class AccessTokenService {
  private static final int ACTIVE_LIMIT = 10;
  private static final int MAX_NAME = 60;
  private static final Set<Integer> LIFETIMES = Set.of(30, 90, 365);
  private static final String COLUMNS =
      "id, name, token_prefix, scopes, created_at, expires_at, last_used_at";

  @Inject AgroalDataSource database;

  /** The token value in the result exists nowhere else and cannot be recovered. */
  @Transactional(rollbackOn = Exception.class)
  public Issued create(UUID author, String name, Integer expiresInDays, List<String> scopes)
      throws SQLException {
    var errors = new LinkedHashMap<String, String>();
    String label = label(name, errors);
    if (expiresInDays == null || !LIFETIMES.contains(expiresInDays)) {
      errors.put("expiresInDays", "Choose 30, 90 or 365 days.");
    }
    String[] granted = granted(scopes, errors);
    if (!errors.isEmpty()) {
      throw new ApiErrorMapper.ValidationException(errors);
    }
    String token = AccessTokenFormat.generate();
    try (var connection = database.getConnection()) {
      requireRoomFor(connection, author);
      var array = connection.createArrayOf("text", granted);
      try (var insert =
          connection.prepareStatement(
              """
              INSERT INTO access_tokens (id, author_id, name, token_hash, token_prefix, scopes,
                  expires_at)
              VALUES (?, ?, ?, ?, ?, ?, now() + make_interval(hours => ?))
              RETURNING\s"""
                  + COLUMNS)) {
        insert.setObject(1, UUID.randomUUID());
        insert.setObject(2, author);
        insert.setString(3, label);
        insert.setBytes(4, AccessTokenFormat.hash(token));
        insert.setString(5, AccessTokenFormat.displayPrefix(token));
        insert.setArray(6, array);
        insert.setInt(7, expiresInDays * 24);
        try (var row = insert.executeQuery()) {
          row.next();
          return new Issued(summary(row), token);
        }
      } finally {
        array.free();
      }
    }
  }

  /** Tokens that were not revoked, newest first. Expired ones are included. */
  public List<Summary> list(UUID author) throws SQLException {
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement(
                "SELECT "
                    + COLUMNS
                    + " FROM access_tokens WHERE author_id = ? AND revoked_at IS NULL"
                    + " ORDER BY created_at DESC, id DESC")) {
      query.setObject(1, author);
      var summaries = new ArrayList<Summary>();
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          summaries.add(summary(rows));
        }
      }
      return summaries;
    }
  }

  /** Takes effect on the next request. Another author's token looks like a missing one. */
  public void revoke(UUID author, UUID id) throws SQLException {
    try (var connection = database.getConnection();
        var update =
            connection.prepareStatement(
                "UPDATE access_tokens SET revoked_at = coalesce(revoked_at, now())"
                    + " WHERE id = ? AND author_id = ?")) {
      update.setObject(1, id);
      update.setObject(2, author);
      if (update.executeUpdate() == 0) {
        throw new WebApplicationException(404);
      }
    }
  }

  /**
   * The grant behind a token that exists, has not expired and was not revoked. Records the use, at
   * most once an hour so that reading does not mean writing.
   */
  public Optional<McpCaller> authenticate(String token) throws SQLException {
    if (!AccessTokenFormat.wellFormed(token)) {
      return Optional.empty();
    }
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement(
                """
                SELECT id, author_id, scopes,
                    last_used_at IS NULL OR last_used_at < now() - interval '1 hour' AS unrecorded
                FROM access_tokens
                WHERE token_hash = ? AND revoked_at IS NULL AND expires_at > now()
                """)) {
      query.setBytes(1, AccessTokenFormat.hash(token));
      try (var row = query.executeQuery()) {
        if (!row.next()) {
          return Optional.empty();
        }
        UUID id = row.getObject("id", UUID.class);
        var array = row.getArray("scopes");
        var scopes = EnumSet.noneOf(Scope.class);
        for (String value : (String[]) array.getArray()) {
          Scope.of(value).ifPresent(scopes::add);
        }
        array.free();
        var caller = new McpCaller(row.getObject("author_id", UUID.class), id, scopes);
        if (row.getBoolean("unrecorded")) {
          recordUse(connection, id);
        }
        return Optional.of(caller);
      }
    }
  }

  private static void recordUse(Connection connection, UUID id) throws SQLException {
    try (var update =
        connection.prepareStatement("UPDATE access_tokens SET last_used_at = now() WHERE id = ?")) {
      update.setObject(1, id);
      update.executeUpdate();
    }
  }

  /** The author row lock makes concurrent creations count each other. */
  private static void requireRoomFor(Connection connection, UUID author) throws SQLException {
    try (var lock =
            connection.prepareStatement("SELECT 1 FROM authors WHERE id = ? FOR NO KEY UPDATE");
        var count =
            connection.prepareStatement(
                "SELECT count(*) FROM access_tokens"
                    + " WHERE author_id = ? AND revoked_at IS NULL AND expires_at > now()")) {
      lock.setObject(1, author);
      try (var row = lock.executeQuery()) {
        if (!row.next()) {
          throw new WebApplicationException(404);
        }
      }
      count.setObject(1, author);
      try (var row = count.executeQuery()) {
        row.next();
        if (row.getInt(1) >= ACTIVE_LIMIT) {
          throw new ApiErrorMapper.LimitException(
              Map.of(
                  "tokens",
                  "You already have " + ACTIVE_LIMIT + " active tokens. Revoke one first."));
        }
      }
    }
  }

  private static String label(String name, Map<String, String> errors) {
    String label = name == null ? "" : name.strip();
    int length = label.codePointCount(0, label.length());
    if (length < 1 || length > MAX_NAME || label.chars().anyMatch(Character::isISOControl)) {
      errors.put("name", "Use a name of 1 to " + MAX_NAME + " characters.");
    }
    return label;
  }

  private static String[] granted(List<String> requested, Map<String, String> errors) {
    var scopes = EnumSet.of(Scope.POSTS_READ);
    if (requested != null) {
      for (String value : requested) {
        var scope = Scope.of(value);
        if (scope.isPresent()) {
          scopes.add(scope.get());
        } else {
          errors.put("scopes", "Choose from posts:read, posts:write and posts:publish.");
        }
      }
    }
    return scopes.stream().map(Scope::value).toArray(String[]::new);
  }

  private static Summary summary(ResultSet row) throws SQLException {
    var scopes = row.getArray("scopes");
    try {
      return new Summary(
          row.getObject("id", UUID.class),
          row.getString("name"),
          row.getString("token_prefix"),
          Arrays.asList((String[]) scopes.getArray()),
          row.getObject("created_at", OffsetDateTime.class),
          row.getObject("expires_at", OffsetDateTime.class),
          row.getObject("last_used_at", OffsetDateTime.class));
    } finally {
      scopes.free();
    }
  }

  public record Summary(
      UUID id,
      String name,
      String tokenPrefix,
      List<String> scopes,
      OffsetDateTime createdAt,
      OffsetDateTime expiresAt,
      OffsetDateTime lastUsedAt) {}

  public record Issued(Summary summary, String token) {}
}
