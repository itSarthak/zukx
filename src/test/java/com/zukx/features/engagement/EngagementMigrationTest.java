package com.zukx.features.engagement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zukx.support.AuthorPublishingFixtures;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class EngagementMigrationTest {
  private static final Properties FIXTURES = new Properties();
  private static final String SCHEMA =
      "schema_test_" + UUID.randomUUID().toString().replace("-", "");
  private static Flyway flyway;
  private Connection connection;

  @BeforeAll
  static void migrate() throws IOException {
    try (var input = EngagementMigrationTest.class.getResourceAsStream("/application.properties")) {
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
    assertTrue(flyway.migrate().migrationsExecuted > 0);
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
  void rollback() throws SQLException {
    connection.rollback();
    connection.close();
  }

  @Test
  void createsEveryEngagementTable() throws SQLException {
    assertEquals(
        Set.of(
            "post_likes",
            "comments",
            "comment_likes",
            "bookmarks",
            "notifications",
            "notification_outbox",
            "author_activity_signals"),
        tables());
  }

  @Test
  void addsAuthorColumnsWithSafeDefaults() throws SQLException {
    assertEquals("character varying", columnType("authors", "display_name"));
    assertEquals("boolean", columnType("authors", "live_activity_toasts"));
    assertEquals("NO", nullable("authors", "live_activity_toasts"));
    assertEquals("YES", nullable("authors", "display_name"));
    assertEquals("YES", nullable("authors", "handle"));
  }

  @Test
  void definesPrimaryAndUniqueKeys() throws SQLException {
    assertEquals(List.of("post_id", "author_id"), primaryKey("post_likes"));
    assertEquals(List.of("id"), primaryKey("comments"));
    assertEquals(List.of("comment_id", "author_id"), primaryKey("comment_likes"));
    assertEquals(List.of("author_id", "post_id"), primaryKey("bookmarks"));
    assertEquals(List.of("id"), primaryKey("notifications"));
    assertEquals(List.of("notification_id"), primaryKey("notification_outbox"));
    assertEquals(List.of("id"), primaryKey("author_activity_signals"));
    assertTrue(constraints("comments", "u").contains("UNIQUE (post_id, id)"));
    assertTrue(
        indexDefinition("notifications_one_per_comment").contains("(recipient_id, comment_id)"));
    assertTrue(indexDefinition("notifications_one_per_comment").contains("kind_code"));
  }

  @Test
  void bindsRepliesLikesAndNotificationsToTheSamePostWithCompositeKeys() throws SQLException {
    var comments = constraints("comments", "f");
    assertTrue(
        comments.stream().anyMatch(c -> c.contains("FOREIGN KEY (post_id, parent_id)")),
        "Replies must reference a comment on the same post: " + comments);
    assertTrue(
        constraints("comment_likes", "f").stream()
            .anyMatch(c -> c.contains("FOREIGN KEY (post_id, comment_id)")));
    assertTrue(
        constraints("notifications", "f").stream()
            .anyMatch(c -> c.contains("FOREIGN KEY (post_id, comment_id)")));
    assertTrue(
        constraints("notification_outbox", "f").stream()
            .anyMatch(c -> c.contains("ON DELETE CASCADE")));
  }

  @Test
  void definesTheKeysetAndClaimIndexes() throws SQLException {
    Set<String> indexes = indexes();
    for (String name :
        List.of(
            "comments_roots",
            "comments_children",
            "comments_by_author",
            "post_likes_by_post",
            "comment_likes_by_comment",
            "bookmarks_by_author_seq",
            "notifications_inbox",
            "notifications_unread",
            "notification_outbox_claim",
            "author_activity_signals_pending")) {
      assertTrue(indexes.contains(name), "Missing index " + name + " in " + indexes);
    }
    assertTrue(indexDefinition("comments_roots").contains("parent_id IS NULL"));
    assertTrue(indexDefinition("comments_children").contains("parent_id IS NOT NULL"));
    assertTrue(indexDefinition("notifications_unread").contains("read_at IS NULL"));
    assertTrue(indexDefinition("notification_outbox_claim").contains("state = 1"));
  }

  @Test
  void rejectsInvalidCommentsAtTheDatabase() throws SQLException {
    var seed = AuthorPublishingFixtures.seedPublishedPost(connection);
    var other = AuthorPublishingFixtures.seedPublishedPost(connection);
    UUID parent = comment(seed.postId(), seed.authorId(), null, "hello");

    rejects(
        "A reply must belong to its parent's post",
        () -> comment(other.postId(), seed.authorId(), parent, "cross-post reply"));
    rejects(
        "A comment is capped at 5,000 characters",
        () -> comment(seed.postId(), seed.authorId(), null, "x".repeat(5001)));
    rejects(
        "A removed comment must have an empty body",
        () -> update("UPDATE comments SET removed_at = now() WHERE id = ?::uuid", parent));
    rejects(
        "A comment cannot be its own parent",
        () -> update("UPDATE comments SET parent_id = id WHERE id = ?::uuid", parent));
    update("UPDATE comments SET removed_at = now(), body = '' WHERE id = ?::uuid", parent);
  }

  @Test
  void rejectsSelfNotificationsAndDuplicatesPerComment() throws SQLException {
    var post = AuthorPublishingFixtures.seedPublishedPost(connection);
    UUID reader = reader();
    UUID item = comment(post.postId(), reader, null, "hello");
    rejects(
        "The actor cannot be the recipient",
        () -> notification(post.postId(), item, reader, reader));
    notification(post.postId(), item, post.authorId(), reader);
    rejects(
        "One notification per recipient per comment",
        () -> notification(post.postId(), item, post.authorId(), reader));
  }

  @Test
  void keepsLikeNotificationsUniquePerActorAndTarget() throws SQLException {
    var post = AuthorPublishingFixtures.seedPublishedPost(connection);
    UUID reader = reader();
    UUID other = reader();
    UUID item = comment(post.postId(), reader, null, "hello");
    likeNotification(3, post.postId(), null, post.authorId(), reader);
    likeNotification(3, post.postId(), null, post.authorId(), other);
    rejects(
        "One article-like item per recipient and actor",
        () -> likeNotification(3, post.postId(), null, post.authorId(), reader));
    likeNotification(4, post.postId(), item, reader, other);
    rejects(
        "One comment-like item per recipient, comment and actor",
        () -> likeNotification(4, post.postId(), item, reader, other));
    rejects(
        "An article like carries no comment",
        () -> likeNotification(3, post.postId(), item, post.authorId(), reader));
    rejects(
        "A comment like needs its comment",
        () -> likeNotification(4, post.postId(), null, reader, other));
    rejects(
        "Unknown kinds are refused", () -> likeNotification(5, post.postId(), item, reader, other));
  }

  @Test
  void aLiveSignalMustBelongToThePostsOwnAuthor() throws SQLException {
    var post = AuthorPublishingFixtures.seedPublishedPost(connection);
    UUID bystander = reader();
    update(
        "INSERT INTO author_activity_signals (id, author_id, post_id) VALUES (gen_random_uuid(), ?::uuid, ?::uuid)",
        post.authorId(),
        post.postId());
    rejects(
        "A signal cannot be addressed to someone who does not own the post",
        () ->
            update(
                "INSERT INTO author_activity_signals (id, author_id, post_id) VALUES (gen_random_uuid(), ?::uuid, ?::uuid)",
                bystander,
                post.postId()));
  }

  @Test
  void keepsTheOutboxRowWithItsNotificationAndRemovesItWithIt() throws SQLException {
    var post = AuthorPublishingFixtures.seedPublishedPost(connection);
    UUID reader = reader();
    UUID item = comment(post.postId(), reader, null, "hello");
    UUID notification = notification(post.postId(), item, post.authorId(), reader);
    update("INSERT INTO notification_outbox (notification_id) VALUES (?::uuid)", notification);
    assertEquals(1, count("notification_outbox"));
    update("DELETE FROM notifications WHERE id = ?::uuid", notification);
    assertEquals(0, count("notification_outbox"));
  }

  @Test
  void numbersNotificationsAndBookmarksMonotonically() throws SQLException {
    var post = AuthorPublishingFixtures.seedPublishedPost(connection);
    var second = AuthorPublishingFixtures.seedPublishedPost(connection);
    UUID reader = reader();
    update(
        "INSERT INTO bookmarks (author_id, post_id) VALUES (?::uuid, ?::uuid)",
        reader,
        post.postId());
    update(
        "INSERT INTO bookmarks (author_id, post_id) VALUES (?::uuid, ?::uuid)",
        reader,
        second.postId());
    try (var query = connection.createStatement();
        var rows = query.executeQuery("SELECT seq FROM bookmarks ORDER BY seq")) {
      assertTrue(rows.next());
      long first = rows.getLong(1);
      assertTrue(rows.next());
      assertTrue(rows.getLong(1) > first);
    }
  }

  // --- helpers ---

  private interface Statement {
    void run() throws SQLException;
  }

  private void rejects(String reason, Statement statement) throws SQLException {
    var savepoint = connection.setSavepoint();
    assertThrows(SQLException.class, statement::run, reason);
    connection.rollback(savepoint);
  }

  private UUID reader() throws SQLException {
    UUID id = UUID.randomUUID();
    update(
        "INSERT INTO authors (id, email, google_subject) VALUES (?::uuid, ?, ?)",
        id,
        id + "@example.test",
        "reader-" + id);
    return id;
  }

  private UUID comment(UUID post, UUID author, UUID parent, String body) throws SQLException {
    UUID id = UUID.randomUUID();
    try (var statement =
        connection.prepareStatement(
            "INSERT INTO comments (id, post_id, author_id, parent_id, body, request_fingerprint)"
                + " VALUES (?, ?, ?, ?, ?, ?)")) {
      statement.setObject(1, id);
      statement.setObject(2, post);
      statement.setObject(3, author);
      statement.setObject(4, parent);
      statement.setString(5, body);
      statement.setBytes(6, new byte[32]);
      statement.executeUpdate();
    }
    return id;
  }

  private UUID notification(UUID post, UUID comment, UUID recipient, UUID actor)
      throws SQLException {
    UUID id = UUID.randomUUID();
    update(
        "INSERT INTO notifications (id, recipient_id, actor_id, kind_code, post_id, comment_id)"
            + " VALUES (?::uuid, ?::uuid, ?::uuid, 1, ?::uuid, ?::uuid)",
        id,
        recipient,
        actor,
        post,
        comment);
    return id;
  }

  private void likeNotification(int kind, UUID post, UUID comment, UUID recipient, UUID actor)
      throws SQLException {
    try (var statement =
        connection.prepareStatement(
            "INSERT INTO notifications (id, recipient_id, actor_id, kind_code, post_id, comment_id)"
                + " VALUES (?, ?, ?, ?, ?, ?)")) {
      statement.setObject(1, UUID.randomUUID());
      statement.setObject(2, recipient);
      statement.setObject(3, actor);
      statement.setInt(4, kind);
      statement.setObject(5, post);
      statement.setObject(6, comment);
      statement.executeUpdate();
    }
  }

  private void update(String sql, Object... inputs) throws SQLException {
    try (var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < inputs.length; i++) {
        statement.setString(i + 1, inputs[i].toString());
      }
      statement.executeUpdate();
    }
  }

  private int count(String table) throws SQLException {
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery("SELECT count(*) FROM " + table)) {
      rows.next();
      return rows.getInt(1);
    }
  }

  private Set<String> tables() throws SQLException {
    var names = new HashSet<String>();
    try (var statement =
        connection.prepareStatement(
            "SELECT table_name FROM information_schema.tables WHERE table_schema = ?"); ) {
      statement.setString(1, SCHEMA);
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          names.add(rows.getString(1));
        }
      }
    }
    names.retainAll(
        Set.of(
            "post_likes",
            "comments",
            "comment_likes",
            "bookmarks",
            "notifications",
            "notification_outbox",
            "author_activity_signals"));
    return names;
  }

  private String columnType(String table, String column) throws SQLException {
    return columnInfo(table, column, "data_type");
  }

  private String nullable(String table, String column) throws SQLException {
    return columnInfo(table, column, "is_nullable");
  }

  private String columnInfo(String table, String column, String field) throws SQLException {
    try (var statement =
        connection.prepareStatement(
            "SELECT "
                + field
                + " FROM information_schema.columns WHERE table_schema = ? AND table_name = ?"
                + " AND column_name = ?")) {
      statement.setString(1, SCHEMA);
      statement.setString(2, table);
      statement.setString(3, column);
      try (var rows = statement.executeQuery()) {
        assertTrue(rows.next(), "Missing column " + table + "." + column);
        return rows.getString(1);
      }
    }
  }

  private List<String> primaryKey(String table) throws SQLException {
    try (var statement =
        connection.prepareStatement(
            """
            SELECT a.attname FROM pg_constraint c
            JOIN pg_class t ON t.oid = c.conrelid
            JOIN pg_namespace n ON n.oid = t.relnamespace
            JOIN unnest(c.conkey) WITH ORDINALITY AS k(attnum, ord) ON true
            JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.attnum
            WHERE c.contype = 'p' AND n.nspname = ? AND t.relname = ?
            ORDER BY k.ord
            """)) {
      statement.setString(1, SCHEMA);
      statement.setString(2, table);
      var columns = new java.util.ArrayList<String>();
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          columns.add(rows.getString(1));
        }
      }
      return columns;
    }
  }

  private List<String> constraints(String table, String type) throws SQLException {
    try (var statement =
        connection.prepareStatement(
            """
            SELECT pg_get_constraintdef(c.oid) FROM pg_constraint c
            JOIN pg_class t ON t.oid = c.conrelid
            JOIN pg_namespace n ON n.oid = t.relnamespace
            WHERE c.contype = ? AND n.nspname = ? AND t.relname = ?
            """)) {
      statement.setString(1, type);
      statement.setString(2, SCHEMA);
      statement.setString(3, table);
      var definitions = new java.util.ArrayList<String>();
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          definitions.add(rows.getString(1));
        }
      }
      return definitions;
    }
  }

  private Set<String> indexes() throws SQLException {
    var names = new HashSet<String>();
    try (var statement =
        connection.prepareStatement("SELECT indexname FROM pg_indexes WHERE schemaname = ?")) {
      statement.setString(1, SCHEMA);
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          names.add(rows.getString(1));
        }
      }
    }
    return names;
  }

  private String indexDefinition(String name) throws SQLException {
    try (var statement =
        connection.prepareStatement(
            "SELECT indexdef FROM pg_indexes WHERE schemaname = ? AND indexname = ?")) {
      statement.setString(1, SCHEMA);
      statement.setString(2, name);
      try (var rows = statement.executeQuery()) {
        assertTrue(rows.next(), "Missing index " + name);
        return rows.getString(1);
      }
    }
  }
}
