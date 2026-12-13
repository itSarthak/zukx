package com.zukx.features.readership;

import com.zukx.features.engagement.api.EngagementErrors;
import com.zukx.features.engagement.service.EngagementRateLimiter;
import com.zukx.features.engagement.service.EngagementRateLimiter.Kind;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import org.jboss.logging.Logger;

/**
 * Unique views and reads.
 *
 * <p>A view is a lifetime-unique visitor per post. A read needs both scroll depth and active time
 * proportional to the article's length, and flips once, never back.
 *
 * <p>Views are written to the database as they happen, which is the moment the article page has
 * already woken it anyway. Reading progress is held in memory and written in batches (see {@link
 * ReadershipBuffer}). Questions that repeat for the same article, such as "is it live?", are
 * answered from short-lived caches (see {@link ReadershipCaches}).
 */
@ApplicationScoped
public class ReadershipService {
  private static final Logger LOG = Logger.getLogger(ReadershipService.class);

  static final int READ_SCROLL_PERCENT = 75;
  static final double WORDS_PER_MINUTE = 220;
  static final double READ_TIME_SHARE = 0.5;

  /**
   * Largest active-time increment one ping may carry. The page pings every 30 seconds, plus once
   * more when the reader leaves, so this leaves room for a late or slow request.
   */
  public static final int MAX_PING_SECONDS = 60;

  /** A visitor's first ping has nothing to be measured against, so it is capped lower. */
  static final int FIRST_PING_SECONDS = 15;

  @Inject AgroalDataSource database;
  @Inject EngagementRateLimiter limiter;
  @Inject ReadershipQueries queries;
  @Inject ReadershipCaches caches;
  @Inject ReadershipBuffer buffer;

  /** Who is visiting: a signed-in account, an anonymous cookie id, or both (just signed in). */
  public record Visitor(
      Optional<UUID> account,
      Optional<UUID> anonymous,
      boolean freshAnonymous,
      Optional<String> fingerprint) {
    public Visitor {
      if (account.isEmpty() && anonymous.isEmpty()) {
        throw new IllegalArgumentException("A visitor needs an account or an anonymous id");
      }
    }

    public Visitor(Optional<UUID> account, Optional<UUID> anonymous) {
      this(account, anonymous, false, Optional.empty());
    }

    String id() {
      return account.map(id -> "u_" + id).orElseGet(() -> "a_" + anonymous.orElseThrow());
    }

    String type() {
      return account.isPresent() ? "user" : "anon";
    }

    UUID rateKey() {
      return account.orElseGet(() -> anonymous.orElseThrow());
    }
  }

  public record Readership(long uniqueViews, Long reads) {}

  @Transactional(rollbackOn = Exception.class)
  public void view(Visitor visitor, UUID post) throws SQLException {
    limiter.check(visitor.rateKey(), Kind.READERSHIP);
    UUID author = liveAuthor(post);
    visitor = resolve(visitor);
    // Authors opening their own article are not readers.
    if (visitor.account().filter(author::equals).isPresent()) {
      return;
    }
    try (var connection = database.getConnection()) {
      if (visitor.account().isPresent() && visitor.anonymous().isPresent()) {
        // A guest just signed in. Anything of theirs still buffered goes to the database first,
        // so the merge sees it and a late write cannot bring the guest id back.
        buffer.flushNowInside(connection);
        queries.mergeAnonymous(
            connection, "a_" + visitor.anonymous().get(), "u_" + visitor.account().get());
      } else {
        // The database is awake for this write; let buffered progress ride along if it is due.
        buffer.flushIfDue(connection);
      }
      if (queries.recordView(connection, post, visitor.id(), visitor.type())) {
        caches.bumpViews(post);
      }
      buffer.viewed(post, visitor.id(), visitor.type());
    }
  }

  /**
   * Adds reading progress. Touches only memory in the usual case. The answer says whether the
   * article now counts as read for this visitor, so the page can stop reporting.
   */
  public boolean progress(Visitor visitor, UUID post, int scrollPercent, int activeSeconds)
      throws SQLException {
    if (scrollPercent < 0 || scrollPercent > 100) {
      throw EngagementErrors.invalid("scrollPercent", "Use a value from 0 to 100.");
    }
    if (activeSeconds < 0 || activeSeconds > MAX_PING_SECONDS) {
      throw EngagementErrors.invalid(
          "activeSeconds", "Use a value from 0 to " + MAX_PING_SECONDS + ".");
    }
    limiter.check(visitor.rateKey(), Kind.READERSHIP);
    UUID author = liveAuthor(post);
    visitor = resolve(visitor);
    if (visitor.account().filter(author::equals).isPresent()) {
      return false;
    }
    if (visitor.account().isPresent() && visitor.anonymous().isPresent()) {
      // Rare: a guest signed in and the first thing the page sent was progress, not a view.
      buffer.flushNow();
      mergeInOwnTransaction(visitor);
    }
    var seen = buffer.record(post, visitor.id(), visitor.type(), scrollPercent, activeSeconds);
    if (seen.needsViewNow()) {
      writeViewNow(post, visitor);
    }
    if (seen.read()) {
      return true;
    }
    if (!seen.tracked() || seen.scroll() < READ_SCROLL_PERCENT) {
      return false;
    }
    double expectedSeconds =
        caches.words.get(post, this::wordsFromDatabase, ReadershipCaches::wordsLifetime)
            / WORDS_PER_MINUTE
            * 60;
    if (seen.seconds() < expectedSeconds * READ_TIME_SHARE) {
      return false;
    }
    // Counts as read for this page session. The database flips it, for good, at the next flush.
    buffer.markRead(post, visitor.id());
    caches.bumpReads(post);
    return true;
  }

  /** Views for everyone; reads only for the article's author. */
  public Readership readership(Optional<UUID> viewer, UUID post) throws SQLException {
    UUID author = liveAuthor(post);
    var counts =
        caches.counts.get(post, this::countsFromDatabase, ReadershipCaches::countsLifetime);
    boolean isAuthor = viewer.filter(author::equals).isPresent();
    return new Readership(counts.views(), isAuthor ? counts.reads() : null);
  }

  // --- helpers ---

  /** The author of a live, public article, from the cache when possible; 404 otherwise. */
  private UUID liveAuthor(UUID post) throws SQLException {
    var gate = caches.gates.get(post, this::gateFromDatabase, ReadershipCaches::gateLifetime);
    if (gate.author() == null) {
      throw EngagementErrors.notFound();
    }
    return gate.author();
  }

  /**
   * A guest whose request arrived without our cookie is either brand new or a browser that does not
   * keep cookies. Their requests are counted under the first anonymous id seen today for the same
   * fingerprint, so a cookie-less reader is one visitor, not a new one per request. Anyone who does
   * keep the cookie is counted under it from their next request on.
   */
  private Visitor resolve(Visitor visitor) throws SQLException {
    if (visitor.account().isPresent()
        || !visitor.freshAnonymous()
        || visitor.fingerprint().isEmpty()) {
      return visitor;
    }
    UUID candidate = visitor.anonymous().get();
    UUID counted =
        caches.aliases.get(
            visitor.fingerprint().get(),
            fingerprint -> aliasFromDatabase(fingerprint, candidate),
            ReadershipCaches::aliasLifetime);
    if (!counted.equals(candidate)) {
      limiter.check(counted, Kind.READERSHIP);
    }
    return new Visitor(Optional.empty(), Optional.of(counted));
  }

  /**
   * A visitor whose page skipped the view request (for example after a reload with a fresh cookie)
   * still counts as a view. Written on their first ping, while the database is awake from the page
   * load. If it fails, the buffer still holds it and the next flush writes it.
   */
  private void writeViewNow(UUID post, Visitor visitor) {
    try (var connection = database.getConnection()) {
      if (queries.ensureView(connection, post, visitor.id(), visitor.type())) {
        caches.bumpViews(post);
      }
      buffer.viewed(post, visitor.id(), visitor.type());
    } catch (SQLException failure) {
      LOG.warn(
          "Could not record a view on the first ping; it will be written with the batch", failure);
    }
  }

  private void mergeInOwnTransaction(Visitor visitor) throws SQLException {
    try (var connection = database.getConnection()) {
      connection.setAutoCommit(false);
      try {
        queries.mergeAnonymous(
            connection, "a_" + visitor.anonymous().get(), "u_" + visitor.account().get());
        connection.commit();
      } catch (SQLException | RuntimeException failure) {
        connection.rollback();
        throw failure;
      }
    }
  }

  private ReadershipCaches.Gate gateFromDatabase(UUID post) throws SQLException {
    try (var connection = database.getConnection()) {
      return new ReadershipCaches.Gate(queries.engageableAuthor(connection, post));
    }
  }

  private ReadershipCaches.Counts countsFromDatabase(UUID post) throws SQLException {
    try (var connection = database.getConnection()) {
      return queries.counts(connection, post);
    }
  }

  private UUID aliasFromDatabase(String fingerprint, UUID candidate) throws SQLException {
    try (var connection = database.getConnection()) {
      return queries.aliasFor(connection, fingerprint, candidate);
    }
  }

  private int wordsFromDatabase(UUID post) throws SQLException {
    try (var connection = database.getConnection()) {
      return queries.wordCount(connection, post);
    }
  }
}
