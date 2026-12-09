package com.zukx.features.engagement.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.zukx.features.engagement.api.EngagementErrors;
import com.zukx.features.engagement.persistence.BookmarkQueries;
import com.zukx.features.engagement.persistence.BookmarkQueries.Filter;
import com.zukx.features.engagement.persistence.BookmarkQueries.Row;
import com.zukx.features.engagement.service.EngagementRateLimiter.Kind;
import com.zukx.shared.http.CursorCodec;
import com.zukx.shared.http.CursorCodec.Position;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Private reading list. Saving requires a live article; removing never does. */
@ApplicationScoped
public class BookmarkService {
  private static final int DEFAULT_LIMIT = 20;
  private static final int MAX_LIMIT = 50;

  @Inject AgroalDataSource database;
  @Inject EngagementVisibility visibility;
  @Inject EngagementRateLimiter limiter;
  @Inject BookmarkQueries queries;
  @Inject CursorCodec cursors;

  @Transactional(rollbackOn = Exception.class)
  public State set(UUID account, UUID post, boolean saved) throws SQLException {
    limiter.check(account, Kind.BOOKMARK);
    try (var connection = database.getConnection()) {
      if (saved) {
        visibility.requireForWrite(connection, post);
        queries.save(connection, account, post);
      } else {
        queries.remove(connection, account, post);
      }
      return new State(saved);
    }
  }

  @Transactional(rollbackOn = Exception.class)
  public Page list(UUID account, String filter, String cursor, Integer limit) throws SQLException {
    Filter selected = parse(filter);
    int size = limit == null ? DEFAULT_LIMIT : limit;
    if (size < 1) {
      throw EngagementErrors.invalid("limit", "Use a limit of at least 1.");
    }
    size = Math.min(size, MAX_LIMIT);
    String scope = "bookmarks:" + selected;
    Position after = cursors.decode(cursor, account, scope);
    try (var connection = database.getConnection()) {
      List<Row> rows =
          queries.page(
              connection, account, selected, after == null ? null : SeqCursor.seq(after), size);
      String next = null;
      if (rows.size() > size) {
        rows = new ArrayList<>(rows.subList(0, size));
        next = cursors.encode(account, scope, SeqCursor.of(rows.get(size - 1).seq()));
      }
      var counts = cursor == null ? queries.counts(connection, account) : null;
      return new Page(
          rows.stream().map(BookmarkService::view).toList(),
          next,
          counts == null
              ? null
              : new Counts(counts.all(), counts.available(), counts.unavailable()));
    }
  }

  private static Filter parse(String filter) {
    if (filter == null || filter.equals("all")) {
      return Filter.ALL;
    }
    return switch (filter) {
      case "available" -> Filter.AVAILABLE;
      case "unavailable" -> Filter.UNAVAILABLE;
      default -> throw EngagementErrors.invalid("filter", "Use all, available, or unavailable.");
    };
  }

  private static Item view(Row row) {
    if (!row.available() || row.handle() == null) {
      return new Item(row.postId(), false, null, null, null, null, row.savedAt());
    }
    return new Item(
        row.postId(),
        true,
        row.title(),
        row.authorName(),
        "/@" + row.handle() + "/" + row.slug(),
        row.summary(),
        row.savedAt());
  }

  public record State(boolean bookmarked) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Item(
      UUID postId,
      boolean available,
      String title,
      String authorName,
      String url,
      String summary,
      OffsetDateTime savedAt) {}

  public record Counts(long all, long available, long unavailable) {}

  /**
   * {@code nextCursor} is always present (null on the last page); {@code counts} is first-page
   * only.
   */
  public record Page(
      List<Item> items,
      String nextCursor,
      @JsonInclude(JsonInclude.Include.NON_NULL) Counts counts) {}
}
