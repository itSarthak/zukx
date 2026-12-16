package com.zukx.features.readership;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.zukx.features.engagement.api.EngagementErrors;
import com.zukx.features.publishing.ReadTime;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.WebApplicationException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@ApplicationScoped
public class ReadershipService {
  @Inject AgroalDataSource database;
  @Inject ReadershipQueries queries;
  @Inject ReadershipCaches caches;
  @Inject ReadStartToken tokens;

  public record Visitor(UUID account, UUID anonymous) {
    String id() {
      return account != null ? "u_" + account : guestId();
    }

    String guestId() {
      return anonymous == null ? null : "a_" + anonymous;
    }

    /**
     * A signed-in reader may claim with any token for the article: they could get one by viewing
     * it, the read is credited to the account, and the time check still runs from the token. This
     * keeps a guest token issued before sign-in usable after the guest cookie is gone.
     */
    boolean accepts(String visitor) {
      return account != null || visitor.equals(guestId()) || anonymous == null;
    }
  }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record View(boolean track, String start) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Read(boolean read, String reason) {
    static Read rejected(String reason) {
      return new Read(false, reason);
    }
  }

  public record Readership(long uniqueViews, long reads) {}

  @Transactional(rollbackOn = Exception.class)
  public View view(Visitor visitor, UUID post) throws SQLException {
    if (visitor.id() == null) {
      throw new WebApplicationException(401);
    }
    try (var connection = database.getConnection()) {
      var gate = liveGate(post, id -> queries.gate(connection, id));
      mergeOrLock(connection, visitor);
      if (gate.author().equals(visitor.account())) {
        return new View(false, null);
      }
      String id = visitor.id();
      if (queries.recordView(connection, post, id, type(id))) {
        caches.invalidateCountsAfterCommit(List.of(post));
      }
      return new View(true, tokens.issue(post, id, Instant.now().getEpochSecond()));
    }
  }

  @Transactional(rollbackOn = Exception.class)
  public Read read(Visitor visitor, UUID post, int scroll, int seconds, String token)
      throws SQLException {
    var start = tokens.verify(token);
    if (start == null || !post.equals(start.post()) || !visitor.accepts(start.visitor())) {
      return Read.rejected("token");
    }
    long elapsed = Instant.now().getEpochSecond() - start.issuedAt();
    if (elapsed >= ReadStartToken.LIFETIME_SECONDS) {
      return Read.rejected("expired");
    }
    if (scroll < 75 || scroll > 100) {
      return Read.rejected("scroll");
    }
    if (seconds < 10 || seconds > elapsed + 5) {
      return Read.rejected("time");
    }

    try (var connection = database.getConnection()) {
      var gate = liveGate(post, id -> queries.gate(connection, id));
      String id = visitor.account() == null ? start.visitor() : visitor.id();
      if (id.equals("u_" + gate.author())) {
        return Read.rejected("token");
      }
      if (seconds < ReadTime.threshold(gate.readSeconds())) {
        return Read.rejected("time");
      }
      var credited =
          visitor.account() == null && id.startsWith("u_")
              ? new Visitor(UUID.fromString(id.substring(2)), null)
              : visitor;
      mergeOrLock(connection, credited);
      if (queries.recordRead(connection, post, id, type(id), scroll, seconds)) {
        caches.invalidateCountsAfterCommit(List.of(post));
      }
      return new Read(true, null);
    }
  }

  public Readership readership(UUID viewer, UUID post) throws SQLException {
    if (viewer == null || !viewer.equals(liveGate(post, this::loadGate).author())) {
      throw new WebApplicationException(403);
    }
    var counts = caches.counts.get(post, this::loadCounts, ReadershipCaches::countsLifetime);
    return new Readership(counts.views(), counts.reads());
  }

  private ReadershipCaches.Gate loadGate(UUID post) throws SQLException {
    try (var connection = database.getConnection()) {
      return queries.gate(connection, post);
    }
  }

  private ReadershipCaches.Counts loadCounts(UUID post) throws SQLException {
    try (var connection = database.getConnection()) {
      return queries.counts(connection, post);
    }
  }

  private ReadershipCaches.Gate liveGate(
      UUID post, TtlCache.Loader<UUID, ReadershipCaches.Gate> load) throws SQLException {
    var gate = caches.gates.get(post, load, ReadershipCaches::gateLifetime);
    if (gate.author() == null) {
      throw EngagementErrors.notFound();
    }
    return gate;
  }

  private void mergeOrLock(Connection connection, Visitor visitor) throws SQLException {
    if (visitor.account() != null && visitor.anonymous() != null) {
      caches.invalidateCountsAfterCommit(
          queries.mergeAnonymous(connection, visitor.anonymous(), visitor.account()));
    } else if (visitor.account() != null) {
      queries.lockAccount(connection, visitor.account());
    }
  }

  private static String type(String visitor) {
    return visitor.startsWith("u_") ? "user" : "anon";
  }
}
