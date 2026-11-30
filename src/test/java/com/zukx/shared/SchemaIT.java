package com.zukx.shared;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SchemaIT {
  private static final Properties FIXTURES = new Properties();
  private static final String SCHEMA =
      "schema_test_" + UUID.randomUUID().toString().replace("-", "");
  private static Flyway flyway;
  private Connection connection;

  @BeforeAll
  static void migrate() throws IOException {
    try (var input = SchemaIT.class.getResourceAsStream("/application.properties")) {
      FIXTURES.load(input);
    }
    flyway =
        Flyway.configure()
            .dataSource(
                FIXTURES.getProperty("quarkus.datasource.jdbc.url"),
                FIXTURES.getProperty("quarkus.datasource.username"),
                FIXTURES.getProperty("quarkus.datasource.password"))
            .defaultSchema(SCHEMA)
            .cleanDisabled(false)
            .load();
    assertTrue(flyway.migrate().migrationsExecuted > 0, "The publishing schema must be migrated");
  }

  @AfterAll
  static void removeTestSchema() {
    if (flyway != null) {
      flyway.clean();
    }
  }

  @BeforeEach
  void startTransaction() throws SQLException {
    connection =
        DriverManager.getConnection(
            FIXTURES.getProperty("quarkus.datasource.jdbc.url"),
            FIXTURES.getProperty("quarkus.datasource.username"),
            FIXTURES.getProperty("quarkus.datasource.password"));
    connection.setSchema(SCHEMA);
    connection.setAutoCommit(false);
  }

  @AfterEach
  void discardTransaction() throws SQLException {
    connection.rollback();
    connection.close();
  }

  @Test
  void enforcesNormalizedIdentityWithoutMakingGoogleSubjectUnique() throws SQLException {
    author("first@example.test");
    UUID second = author("second@example.test");
    expect("23505", () -> author("first@example.test"));
    expect("23514", () -> author("FIRST@example.test"));
    execute("UPDATE authors SET handle = 'first-author' WHERE email = 'first@example.test'");
    expect(
        "23505", () -> execute("UPDATE authors SET handle = 'first-author' WHERE id = ?", second));
    expect("23514", () -> execute("UPDATE authors SET handle = 'Wrong' WHERE id = ?", second));
  }

  @Test
  void enforcesOwnershipOfProfileThumbnailAndDraftLinks() throws SQLException {
    UUID owner = author("owner@example.test");
    UUID other = author("other@example.test");
    UUID post = draft(owner);
    UUID asset = UUID.randomUUID();
    execute(
        "INSERT INTO assets (id, owner_author_id, storage_key, mime_type, size_bytes)"
            + " VALUES (?, ?, 'fixture/image', 'image/png', 300)",
        asset,
        other);
    expect(
        "23503",
        () -> execute("UPDATE authors SET profile_image_asset_id = ? WHERE id = ?", asset, owner));
    expect(
        "23503",
        () ->
            execute(
                "UPDATE working_drafts SET thumbnail_asset_id = ? WHERE post_id = ?", asset, post));
    expect(
        "23503",
        () ->
            execute(
                "INSERT INTO draft_assets (post_id, author_id, asset_id) VALUES (?, ?, ?)",
                post,
                owner,
                asset));
  }

  @Test
  void validatesDocumentAndLifecycleAtTransactionBoundaries() throws SQLException {
    UUID owner = author("owner@example.test");
    UUID post = draft(owner);
    expect(
        "23514",
        () -> execute("UPDATE working_drafts SET blocks = '{}'::jsonb WHERE post_id = ?", post));
    expect(
        "23514",
        () ->
            execute(
                "UPDATE working_drafts SET blocks = '[{\"id\":\"one\"},{\"id\":\"one\"}]'::jsonb WHERE post_id = ?",
                post));
    expect(
        "23514",
        () ->
            execute(
                "UPDATE working_drafts SET content_format_version = 0 WHERE post_id = ?", post));
    expect("23514", () -> execute("UPDATE posts SET revision = 0 WHERE id = ?", post));
    expect(
        "23514",
        () -> {
          execute("UPDATE posts SET featured_position = 1 WHERE id = ?", post);
          execute("SET CONSTRAINTS ALL IMMEDIATE");
        });
    execute("UPDATE posts SET lifecycle_state_code = 2 WHERE id = ?", post);
    execute("SET CONSTRAINTS ALL IMMEDIATE");
    execute("SET CONSTRAINTS ALL DEFERRED");
    expect(
        "23514",
        () -> {
          execute("UPDATE posts SET lifecycle_state_code = 3 WHERE id = ?", post);
          execute("SET CONSTRAINTS ALL IMMEDIATE");
        });
    execute("UPDATE posts SET lifecycle_state_code = 3 WHERE id = ?", post);
    execute("DELETE FROM working_drafts WHERE post_id = ?", post);
    execute("SET CONSTRAINTS ALL IMMEDIATE");
  }

  private UUID author(String email) throws SQLException {
    UUID id = UUID.randomUUID();
    execute(
        "INSERT INTO authors (id, email, google_subject) VALUES (?, ?, 'fixture-subject')",
        id,
        email);
    return id;
  }

  private UUID draft(UUID owner) throws SQLException {
    UUID id = UUID.randomUUID();
    execute("INSERT INTO posts (id, author_id) VALUES (?, ?)", id, owner);
    execute("INSERT INTO working_drafts (post_id, author_id) VALUES (?, ?)", id, owner);
    return id;
  }

  private void execute(String sql, Object... parameters) throws SQLException {
    try (var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < parameters.length; i++) {
        statement.setObject(i + 1, parameters[i]);
      }
      statement.execute();
    }
  }

  private void expect(String sqlState, SqlOperation operation) throws SQLException {
    var before = connection.setSavepoint();
    try {
      assertEquals(sqlState, assertThrows(SQLException.class, operation::run).getSQLState());
    } finally {
      connection.rollback(before);
      connection.releaseSavepoint(before);
    }
  }

  @FunctionalInterface
  private interface SqlOperation {
    void run() throws SQLException;
  }
}
