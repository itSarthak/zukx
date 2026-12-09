package com.zukx.features.engagement.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.zukx.features.engagement.api.EngagementErrors;
import com.zukx.features.engagement.persistence.CommentQueries;
import com.zukx.features.engagement.persistence.CommentQueries.PathNode;
import com.zukx.features.engagement.persistence.CommentQueries.Row;
import com.zukx.features.engagement.service.EngagementRateLimiter.Kind;
import com.zukx.shared.http.CursorCodec;
import com.zukx.shared.http.CursorCodec.Position;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@ApplicationScoped
public class CommentService {
  public static final int MAX_CODE_POINTS = 5000;
  private static final int DEFAULT_LIMIT = 25;
  private static final int MAX_LIMIT = 50;
  private static final String ROOTS = "roots";
  static final String REMOVED_AUTHOR = "[deleted]";

  @Inject AgroalDataSource database;
  @Inject EngagementVisibility visibility;
  @Inject EngagementRateLimiter limiter;
  @Inject CommentQueries queries;
  @Inject CursorCodec cursors;
  @Inject NotificationService notifications;

  @Transactional(rollbackOn = Exception.class)
  public Page list(Optional<UUID> viewer, UUID post, UUID parent, String cursor, Integer limit)
      throws SQLException {
    int size = limit == null ? DEFAULT_LIMIT : limit;
    if (size < 1) {
      throw EngagementErrors.invalid("limit", "Use a limit of at least 1.");
    }
    size = Math.min(size, MAX_LIMIT);
    try (var connection = database.getConnection()) {
      requireReadable(connection, post);
      if (parent != null && !queries.exists(connection, post, parent)) {
        throw EngagementErrors.notFound();
      }
      String scope = parent == null ? ROOTS : parent.toString();
      Position after = cursors.decode(cursor, post, scope);
      List<Row> rows = queries.page(connection, post, parent, after, size);
      String next = null;
      if (rows.size() > size) {
        rows = new ArrayList<>(rows.subList(0, size));
        Row last = rows.get(size - 1);
        next = cursors.encode(post, scope, new Position(last.createdAt(), last.id()));
      }
      return new Page(views(connection, post, rows, viewer), next);
    }
  }

  /** Creates a comment. {@code created} is false for an identical replay. */
  @Transactional(rollbackOn = Exception.class)
  public Created create(UUID account, UUID post, UUID id, UUID parent, String rawBody)
      throws SQLException {
    String body = normalize(rawBody);
    limiter.check(account, Kind.COMMENT);
    byte[] fingerprint = fingerprint(account, post, parent, body);
    try (var connection = database.getConnection()) {
      visibility.requireForWrite(connection, post);
      if (parent != null && !queries.exists(connection, post, parent)) {
        throw EngagementErrors.invalid("parentId", "Reply to a comment on this article.");
      }
      if (queries.insert(connection, id, post, account, parent, body, fingerprint)) {
        notifications.onComment(connection, post, id, parent, account);
        return new Created(view(connection, post, id, Optional.of(account)), true);
      }
      var existing = queries.stored(connection, id).orElseThrow(EngagementErrors::conflict);
      if (!existing.postId().equals(post)
          || !existing.authorId().equals(account)
          || !MessageDigest.isEqual(existing.fingerprint(), fingerprint)) {
        throw EngagementErrors.conflict();
      }
      return new Created(view(connection, post, id, Optional.of(account)), false);
    }
  }

  /** Only the comment's own author may remove it; anyone else sees a plain 404. */
  @Transactional(rollbackOn = Exception.class)
  public Comment delete(UUID account, UUID post, UUID id) throws SQLException {
    try (var connection = database.getConnection()) {
      visibility.requireForWrite(connection, post);
      if (!queries.remove(connection, post, id, account)) {
        throw EngagementErrors.notFound();
      }
      return view(connection, post, id, Optional.of(account));
    }
  }

  @Transactional(rollbackOn = Exception.class)
  public LikeService.LikeState like(UUID account, UUID post, UUID id, boolean liked)
      throws SQLException {
    limiter.check(account, Kind.LIKE);
    try (var connection = database.getConnection()) {
      var row = queries.find(connection, post, id).orElseThrow(EngagementErrors::notFound);
      if (liked) {
        visibility.requireForWrite(connection, post);
        if (row.removed()) {
          throw EngagementErrors.notFound();
        }
        if (queries.like(connection, post, id, account)) {
          notifications.onCommentLike(connection, post, id, row.authorId(), account);
        }
        return new LikeService.LikeState(true, queries.likeCount(connection, id));
      }
      // Unliking stays allowed after the article is hidden or the comment is removed.
      queries.unlike(connection, id, account);
      return new LikeService.LikeState(
          false, visibility.isEngageable(connection, post) ? queries.likeCount(connection, id) : 0);
    }
  }

  /** The root-to-target path for a deep link, with cursors that start each sibling list there. */
  @Transactional(rollbackOn = Exception.class)
  public Context context(Optional<UUID> viewer, UUID post, UUID id) throws SQLException {
    try (var connection = database.getConnection()) {
      requireReadable(connection, post);
      Row target = queries.find(connection, post, id).orElseThrow(EngagementErrors::notFound);
      if (target.removed()) {
        throw EngagementErrors.notFound();
      }
      var path = new ArrayList<PathEntry>();
      for (PathNode node : queries.path(connection, post, id)) {
        String scope = node.parentId() == null ? ROOTS : node.parentId().toString();
        String cursor =
            node.previous() == null ? null : cursors.encode(post, scope, node.previous());
        path.add(new PathEntry(node.id(), cursor));
      }
      return new Context(path, view(connection, post, id, viewer));
    }
  }

  // --- helpers ---

  private void requireReadable(Connection connection, UUID post) throws SQLException {
    if (!visibility.isEngageable(connection, post)) {
      throw EngagementErrors.notFound();
    }
  }

  private Comment view(Connection connection, UUID post, UUID id, Optional<UUID> viewer)
      throws SQLException {
    var row = queries.find(connection, post, id).orElseThrow(EngagementErrors::notFound);
    return views(connection, post, List.of(row), viewer).get(0);
  }

  private List<Comment> views(
      Connection connection, UUID post, List<Row> rows, Optional<UUID> viewer) throws SQLException {
    var ids = rows.stream().map(Row::id).toList();
    Map<UUID, Long> replies = queries.replyCounts(connection, post, ids);
    Map<UUID, Long> likes = queries.likeCounts(connection, post, ids);
    Set<UUID> liked =
        viewer.isPresent() ? queries.likedBy(connection, ids, viewer.get()) : Set.of();
    var views = new ArrayList<Comment>();
    for (Row row : rows) {
      boolean owner = viewer.isPresent() && viewer.get().equals(row.authorId());
      Viewer state =
          viewer.isEmpty()
              ? null
              : new Viewer(row.removed() ? null : liked.contains(row.id()), owner);
      views.add(
          new Comment(
              row.id(),
              row.parentId(),
              row.createdAt(),
              row.removed()
                  ? new Author(REMOVED_AUTHOR, 0, false, null, null)
                  : new Author(
                      row.displayName(),
                      AvatarTone.of(row.authorId()),
                      row.articleAuthor(),
                      row.avatarAssetId(),
                      AvatarTone.seedUnless(row.avatarAssetId(), row.authorId())),
              row.removed() ? null : row.body(),
              row.removed(),
              row.removed() ? null : likes.getOrDefault(row.id(), 0L),
              replies.getOrDefault(row.id(), 0L),
              state));
    }
    return views;
  }

  /** Trims, then enforces 1 to 5,000 Unicode code points. Counting matches the browser. */
  static String normalize(String raw) {
    if (raw == null) {
      throw EngagementErrors.invalid("body", "Write a comment.");
    }
    String body = raw.strip();
    int length = body.codePointCount(0, body.length());
    if (length == 0 || body.indexOf('\u0000') >= 0) {
      throw EngagementErrors.invalid("body", "Write a comment.");
    }
    if (length > MAX_CODE_POINTS) {
      throw EngagementErrors.invalid("body", "Keep comments to 5,000 characters.");
    }
    return body;
  }

  static byte[] fingerprint(UUID account, UUID post, UUID parent, String body) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      digest.update((account + "|" + post + "|" + parent + "|").getBytes(StandardCharsets.UTF_8));
      return digest.digest(body.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException(unavailable);
    }
  }

  public record Author(
      String displayName,
      int avatarTone,
      boolean isArticleAuthor,
      @JsonInclude(JsonInclude.Include.NON_NULL) UUID avatarAssetId,
      @JsonInclude(JsonInclude.Include.NON_NULL) Integer avatarSeed) {}

  public record Viewer(@JsonInclude(JsonInclude.Include.NON_NULL) Boolean liked, boolean isOwner) {}

  public record Comment(
      UUID id,
      UUID parentId,
      OffsetDateTime createdAt,
      Author author,
      @JsonInclude(JsonInclude.Include.NON_NULL) String body,
      boolean removed,
      @JsonInclude(JsonInclude.Include.NON_NULL) Long likeCount,
      long replyCount,
      Viewer viewer) {}

  public record Page(List<Comment> items, String nextCursor) {}

  public record Created(Comment comment, boolean created) {}

  public record PathEntry(UUID id, String siblingsCursor) {}

  public record Context(List<PathEntry> path, Comment target) {}
}
