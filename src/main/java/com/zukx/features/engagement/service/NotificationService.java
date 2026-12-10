package com.zukx.features.engagement.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.zukx.features.engagement.api.EngagementErrors;
import com.zukx.features.engagement.live.LikeToast;
import com.zukx.features.engagement.live.NotificationCreated;
import com.zukx.features.engagement.persistence.NotificationQueries;
import com.zukx.features.engagement.persistence.NotificationQueries.Row;
import com.zukx.shared.http.CursorCodec;
import com.zukx.shared.http.CursorCodec.Position;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Creates inbox items inside the comment or like transaction and serves the recipient's inbox. */
@ApplicationScoped
public class NotificationService {
  static final int POST_COMMENT = 1;
  static final int COMMENT_REPLY = 2;
  static final int POST_LIKE = 3;
  static final int COMMENT_LIKE = 4;
  private static final int DEFAULT_LIMIT = 20;
  private static final int MAX_LIMIT = 50;
  private static final int EXCERPT_CODE_POINTS = 140;

  @Inject AgroalDataSource database;
  @Inject NotificationQueries queries;
  @Inject NotificationBoundary boundary;
  @Inject CursorCodec cursors;
  @Inject Event<NotificationCreated> created;
  @Inject Event<LikeToast> likeToasts;

  /**
   * Called inside the comment-insert transaction, so the notification and its outbox row commit or
   * roll back with the comment. A root comment notifies the article's author; a reply notifies the
   * parent comment's author. Nobody is notified about their own action.
   */
  public void onComment(Connection connection, UUID post, UUID comment, UUID parent, UUID actor)
      throws SQLException {
    UUID recipient =
        parent == null
            ? queries.postAuthor(connection, post)
            : queries.commentAuthor(connection, post, parent);
    if (recipient == null || recipient.equals(actor)) {
      return;
    }
    announce(
        queries.insertWithOutbox(
            connection,
            recipient,
            actor,
            parent == null ? POST_COMMENT : COMMENT_REPLY,
            post,
            comment),
        recipient);
  }

  /**
   * Called inside the like transaction when the like is new. Tells the article's author in their
   * inbox (once per liker) and announces the opt-in live toast. The toast follows the inbox item: a
   * repeat like by the same person creates neither, so unlike and like again can never interrupt an
   * author who is writing. Nobody is notified about their own like.
   */
  public void onLike(Connection connection, UUID post, UUID liker) throws SQLException {
    UUID recipient = queries.postAuthor(connection, post);
    if (recipient == null || recipient.equals(liker)) {
      return;
    }
    UUID notification =
        queries.insertWithOutbox(connection, recipient, liker, POST_LIKE, post, null);
    if (notification != null) {
      announce(notification, recipient);
      UUID toastAuthor = queries.likeToastAuthor(connection, post, liker);
      if (toastAuthor != null) {
        likeToasts.fire(new LikeToast(toastAuthor, post));
      }
    }
  }

  /**
   * Called inside the like transaction when the comment like is new. {@code author} is the liked
   * comment's author, whether it is a root comment or a reply.
   */
  public void onCommentLike(Connection connection, UUID post, UUID comment, UUID author, UUID liker)
      throws SQLException {
    if (author == null || author.equals(liker)) {
      return;
    }
    announce(
        queries.insertWithOutbox(connection, author, liker, COMMENT_LIKE, post, comment), author);
  }

  /**
   * Tells the live sender about a new notification. Observers run only after this transaction
   * commits, so a rolled-back comment or like announces nothing.
   */
  private void announce(UUID notification, UUID recipient) {
    if (notification != null) {
      created.fire(new NotificationCreated(notification, recipient));
    }
  }

  @Transactional(rollbackOn = Exception.class)
  public Page list(UUID recipient, boolean unreadOnly, String cursor, Integer limit)
      throws SQLException {
    int size = limit == null ? DEFAULT_LIMIT : limit;
    if (size < 1) {
      throw EngagementErrors.invalid("limit", "Use a limit of at least 1.");
    }
    size = Math.min(size, MAX_LIMIT);
    String scope = unreadOnly ? "unread" : "all";
    Position after = cursors.decode(cursor, recipient, "notifications:" + scope);
    try (var connection = database.getConnection()) {
      List<Row> rows =
          queries.page(
              connection, recipient, unreadOnly, after == null ? null : SeqCursor.seq(after), size);
      String next = null;
      if (rows.size() > size) {
        rows = new ArrayList<>(rows.subList(0, size));
        next =
            cursors.encode(
                recipient, "notifications:" + scope, SeqCursor.of(rows.get(size - 1).seq()));
      }
      var counts = queries.counts(connection, recipient);
      return new Page(
          rows.stream().map(NotificationService::view).toList(),
          next,
          new Counts(counts.unread(), counts.all()),
          boundary.issue(recipient, queries.newestSeq(connection, recipient)));
    }
  }

  @Transactional(rollbackOn = Exception.class)
  public long unread(UUID recipient) throws SQLException {
    try (var connection = database.getConnection()) {
      return queries.counts(connection, recipient).unread();
    }
  }

  /** Idempotent. Returns where the notification leads, or null when its target is unavailable. */
  @Transactional(rollbackOn = Exception.class)
  public ReadResult read(UUID recipient, UUID id) throws SQLException {
    try (var connection = database.getConnection()) {
      if (!queries.markRead(connection, recipient, id)) {
        throw EngagementErrors.notFound();
      }
      Row row = queries.find(connection, recipient, id).orElseThrow(EngagementErrors::notFound);
      String anchor = row.commentId() == null ? "" : "#comment-" + row.commentId();
      String target =
          row.available() && row.handle() != null
              ? "/@" + row.handle() + "/" + row.slug() + anchor
              : null;
      return new ReadResult(true, target);
    }
  }

  @Transactional(rollbackOn = Exception.class)
  public MarkedAll readAll(UUID recipient, String through) throws SQLException {
    long seq = boundary.verify(recipient, through);
    try (var connection = database.getConnection()) {
      int marked = queries.markThrough(connection, recipient, seq);
      return new MarkedAll(marked, queries.counts(connection, recipient).unread());
    }
  }

  // --- helpers ---

  private static Item view(Row row) {
    if (!row.available()) {
      return new Item(row.id(), null, null, null, null, row.createdAt(), row.read(), false);
    }
    return new Item(
        row.id(),
        kindName(row.kind()),
        new Actor(
            row.actorName(),
            AvatarTone.of(row.actorId()),
            row.actorAvatarAssetId(),
            AvatarTone.seedUnless(row.actorAvatarAssetId(), row.actorId())),
        row.title(),
        row.kind() == POST_LIKE ? null : excerpt(row.body()),
        row.createdAt(),
        row.read(),
        true);
  }

  private static String kindName(int kind) {
    return switch (kind) {
      case POST_COMMENT -> "post_comment";
      case COMMENT_REPLY -> "comment_reply";
      case POST_LIKE -> "post_like";
      case COMMENT_LIKE -> "comment_like";
      default -> throw new IllegalStateException("Unknown notification kind " + kind);
    };
  }

  static String excerpt(String body) {
    String flat = body == null ? "" : body.replaceAll("\\s+", " ").strip();
    if (flat.codePointCount(0, flat.length()) <= EXCERPT_CODE_POINTS) {
      return flat;
    }
    int end = flat.offsetByCodePoints(0, EXCERPT_CODE_POINTS - 1);
    return flat.substring(0, end).stripTrailing() + "…";
  }

  public record Actor(
      String displayName,
      int avatarTone,
      @JsonInclude(JsonInclude.Include.NON_NULL) UUID avatarAssetId,
      @JsonInclude(JsonInclude.Include.NON_NULL) Integer avatarSeed) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Item(
      UUID id,
      String kind,
      Actor actor,
      String postTitle,
      String excerpt,
      OffsetDateTime createdAt,
      boolean read,
      boolean available) {}

  public record Counts(long unread, long all) {}

  public record Page(List<Item> items, String nextCursor, Counts counts, String markAllThrough) {}

  public record ReadResult(boolean read, String targetUrl) {}

  public record MarkedAll(int marked, long unread) {}
}
