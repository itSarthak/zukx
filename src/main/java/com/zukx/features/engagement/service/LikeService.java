package com.zukx.features.engagement.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.zukx.features.engagement.api.EngagementErrors;
import com.zukx.features.engagement.persistence.LikeQueries;
import com.zukx.shared.http.CursorCodec;
import com.zukx.shared.http.CursorCodec.Position;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.WebApplicationException;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@ApplicationScoped
public class LikeService {
  @Inject AgroalDataSource database;
  @Inject EngagementVisibility visibility;
  @Inject EngagementRateLimiter limiter;
  @Inject LikeQueries likes;
  @Inject NotificationService notifications;
  @Inject CursorCodec cursors;

  private static final int DEFAULT_LIMIT = 30;
  private static final int MAX_LIMIT = 50;
  private static final String LIKERS = "likers";

  @Transactional(rollbackOn = Exception.class)
  public LikeState set(UUID account, UUID post, boolean liked) throws SQLException {
    limiter.check(account, EngagementRateLimiter.Kind.LIKE);
    try (var connection = database.getConnection()) {
      if (liked) {
        visibility.requireForWrite(connection, post);
        // Authors do not like their own articles; they see who liked them instead.
        if (account.equals(likes.postAuthor(connection, post))) {
          throw new WebApplicationException(403);
        }
        if (likes.like(connection, post, account)) {
          notifications.onLike(connection, post, account);
        }
        return new LikeState(true, likes.count(connection, post));
      }
      // Unliking is always allowed, even after the article is archived or unpublished, so a like
      // can never get stuck. A hidden article's count is not revealed.
      likes.unlike(connection, post, account);
      return new LikeState(
          false, visibility.isEngageable(connection, post) ? likes.count(connection, post) : 0);
    }
  }

  /** Counts for everyone; viewer flags only for a signed-in reader. */
  @Transactional(rollbackOn = Exception.class)
  public Engagement engagement(Optional<UUID> viewer, UUID post) throws SQLException {
    try (var connection = database.getConnection()) {
      if (!visibility.isEngageable(connection, post)) {
        throw EngagementErrors.notFound();
      }
      var state =
          viewer
              .map(
                  account -> {
                    try {
                      return new ViewerState(
                          likes.liked(connection, post, account),
                          likes.bookmarked(connection, post, account),
                          account.equals(likes.postAuthor(connection, post)));
                    } catch (SQLException failure) {
                      throw new IllegalStateException(failure);
                    }
                  })
              .orElse(null);
      return new Engagement(
          likes.count(connection, post), likes.commentCount(connection, post), state);
    }
  }

  public record LikeState(boolean liked, long likeCount) {}

  /** Who liked an article, newest first. Only the article's author may ask. */
  @Transactional(rollbackOn = Exception.class)
  public Likers likers(UUID account, UUID post, String cursor, Integer limit) throws SQLException {
    int size = limit == null ? DEFAULT_LIMIT : limit;
    if (size < 1) {
      throw EngagementErrors.invalid("limit", "Use a limit of at least 1.");
    }
    size = Math.min(size, MAX_LIMIT);
    try (var connection = database.getConnection()) {
      // Anyone else, and any article that is not live, gets the same plain 404.
      if (!visibility.isEngageable(connection, post)
          || !account.equals(likes.postAuthor(connection, post))) {
        throw EngagementErrors.notFound();
      }
      Position after = cursors.decode(cursor, post, LIKERS);
      var rows = likes.likers(connection, post, after, size);
      String next = null;
      if (rows.size() > size) {
        rows = new ArrayList<>(rows.subList(0, size));
        var last = rows.get(size - 1);
        next = cursors.encode(post, LIKERS, new Position(last.likedAt(), last.id()));
      }
      return new Likers(
          rows.stream()
              .map(
                  row ->
                      new LikerView(
                          row.displayName(),
                          AvatarTone.of(row.id()),
                          row.avatarAssetId(),
                          AvatarTone.seedUnless(row.avatarAssetId(), row.id()),
                          row.likedAt()))
              .toList(),
          next,
          likes.count(connection, post));
    }
  }

  public record ViewerState(boolean liked, boolean bookmarked, boolean isAuthor) {}

  public record LikerView(
      String displayName,
      int avatarTone,
      @JsonInclude(JsonInclude.Include.NON_NULL) UUID avatarAssetId,
      @JsonInclude(JsonInclude.Include.NON_NULL) Integer avatarSeed,
      OffsetDateTime likedAt) {}

  public record Likers(List<LikerView> items, String nextCursor, long total) {}

  public record Engagement(long likeCount, long commentCount, ViewerState viewer) {}
}
