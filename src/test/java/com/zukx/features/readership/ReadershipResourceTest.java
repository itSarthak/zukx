package com.zukx.features.readership;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.support.AuthorPublishingFixtures;
import com.zukx.support.AuthorPublishingFixtures.Seed;
import com.zukx.support.EngagementApi;
import com.zukx.support.OwnerApi;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class ReadershipResourceTest {
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @TestHTTPResource URI base;

  @ConfigProperty(name = "zukx.auth.service-signing-secret")
  String key;

  @Inject ReadershipBuffer buffer;

  private static final long SECOND = 1_000_000_000L;

  /** The buffer's clock, so a test can let time pass without waiting. */
  private final AtomicLong tick = new AtomicLong();

  @BeforeEach
  void startWithAnEmptyBufferAndAFakeClock() throws Exception {
    buffer.flushNow();
    tick.set(1_000_000L * SECOND);
    buffer.useClock(tick::get);
  }

  @AfterEach
  void putTheRealClockBack() throws Exception {
    buffer.flushNow();
    buffer.useClock(System::nanoTime);
    buffer.useFallback(Duration.ofMinutes(30));
  }

  /** Writes everything buffered, as the piggyback or the fallback would. */
  private void flush() throws SQLException {
    buffer.flushNow();
  }

  @Test
  void aVisitorIsCountedOnceNoMatterHowOftenTheyReturn() throws Exception {
    Seed post = seed();
    UUID guest = UUID.randomUUID();
    for (int i = 0; i < 3; i++) {
      assertEquals(204, view(null, guest, post.postId()).statusCode());
    }
    assertEquals(1, counts(post.postId())[0]);
    assertEquals(3, scalar("SELECT view_count FROM post_views WHERE post_id = ?", post.postId()));
    assertEquals(204, view(null, UUID.randomUUID(), post.postId()).statusCode());
    assertEquals(2, counts(post.postId())[0]);
  }

  @Test
  void signedInReadersAreCountedByAccountAcrossDevices() throws Exception {
    Seed post = seed();
    UUID reader = OwnerApi.author(database);
    view(reader, UUID.randomUUID(), post.postId());
    view(reader, UUID.randomUUID(), post.postId());
    assertEquals(1, counts(post.postId())[0]);
  }

  @Test
  void readingProgressAloneStillCountsTheVisit() throws Exception {
    Seed post = seed();
    UUID guest = UUID.randomUUID();
    // The page skipped its view request, as it does after a reload with a fresh cookie.
    progress(null, guest, post.postId(), 100, 5);
    assertEquals(1, counts(post.postId())[0]);
    // A later view request from the same visitor is not a second unique view.
    view(null, guest, post.postId());
    progress(null, guest, post.postId(), 100, 5);
    assertEquals(1, counts(post.postId())[0]);
    assertEquals(1, scalar("SELECT count(*) FROM post_views WHERE post_id = ?", post.postId()));
  }

  @Test
  void signingInMidwayThroughReadingDoesNotCountTheGuestTwice() throws Exception {
    Seed post = seed();
    UUID cookie = UUID.randomUUID();
    UUID reader = OwnerApi.author(database);
    view(null, cookie, post.postId());
    // After signing in the page sends progress, not a new view, because it already sent one.
    progress(reader, cookie, post.postId(), 60, 5);
    assertEquals(1, counts(post.postId())[0]);
    assertEquals(0, scalar("SELECT count(*) FROM post_views WHERE visitor_id = ?", "a_" + cookie));
  }

  @Test
  void aBrowserThatKeepsNoCookieIsOneVisitorForTheDay() throws Exception {
    Seed post = seed();
    longArticle(post.postId(), 440); // 60 s of active time makes a read
    String fp = fingerprint();
    // Every request arrives as a "fresh" visitor with a new random id, as when cookies are blocked.
    assertEquals(204, cookieless(post.postId(), "view", fp, null).statusCode());
    for (int i = 0; i < 5; i++) {
      assertEquals(204, cookieless(post.postId(), "view", fp, null).statusCode());
    }
    assertEquals(1, counts(post.postId())[0]);
    assertEquals(1, scalar("SELECT count(*) FROM post_views WHERE post_id = ?", post.postId()));

    // Progress under fresh ids still adds up on the one visitor and can become a read.
    for (int i = 0; i < 5; i++) {
      assertEquals(
          200,
          cookieless(
                  post.postId(),
                  "read-progress",
                  fp,
                  "{\"scrollPercent\":100,\"activeSeconds\":15}")
              .statusCode());
      rewind(post.postId(), "", 60);
    }
    assertEquals(1, counts(post.postId())[0]);
    assertEquals(1, counts(post.postId())[1]);
    assertEquals(
        1, scalar("SELECT count(*) FROM post_engagement WHERE post_id = ?", post.postId()));
  }

  @Test
  void differentFingerprintsAreDifferentVisitors() throws Exception {
    Seed post = seed();
    cookieless(post.postId(), "view", fingerprint(), null);
    cookieless(post.postId(), "view", fingerprint(), null);
    assertEquals(2, counts(post.postId())[0]);
  }

  @Test
  void aNewcomerBehindTheSameAddressIsStillCountedOnceTheirCookieWorks() throws Exception {
    Seed post = seed();
    String fp = fingerprint();
    cookieless(post.postId(), "view", fp, null); // first person, counted under the alias
    // Second person, same address and browser: their first view folds into the first visitor...
    UUID second = UUID.randomUUID();
    sendWith(
        null,
        second,
        "\"vnew\":true,\"fp\":\"" + fp + "\"",
        "POST",
        "/posts/" + post.postId() + "/view",
        null);
    assertEquals(1, counts(post.postId())[0]);
    // ...but once their own cookie comes back with progress, they are counted as themselves.
    progress(null, second, post.postId(), 20, 5);
    assertEquals(2, counts(post.postId())[0]);
  }

  @Test
  void aFingerprintIsOnlyTrustedWhenWellFormed() throws Exception {
    Seed post = seed();
    UUID guest = UUID.randomUUID();
    var response =
        sendWith(
            null,
            guest,
            "\"vnew\":true,\"fp\":\"203.0.113.9\"",
            "POST",
            "/posts/" + post.postId() + "/view",
            null);
    assertEquals(204, response.statusCode());
    assertEquals(0, scalar("SELECT count(*) FROM visitor_aliases WHERE visitor_id = ?", guest));
    assertEquals(1, counts(post.postId())[0]);
  }

  @Test
  void oldAliasesAreDroppedWhenNewOnesAreWritten() throws Exception {
    Seed post = seed();
    String stale = fingerprint();
    cookieless(post.postId(), "view", stale, null);
    try (var connection = database.getConnection();
        var update =
            connection.prepareStatement(
                "UPDATE visitor_aliases SET created_at = now() - interval '3 days' WHERE fingerprint = ?")) {
      update.setString(1, stale);
      update.executeUpdate();
    }
    cookieless(post.postId(), "view", fingerprint(), null);
    assertEquals(0, scalar("SELECT count(*) FROM visitor_aliases WHERE fingerprint = ?", stale));
  }

  @Test
  void anAuthorOpeningTheirOwnArticleIsNotAView() throws Exception {
    Seed post = seed();
    assertEquals(204, view(post.authorId(), null, post.postId()).statusCode());
    assertEquals(0, counts(post.postId())[0]);
  }

  @Test
  void signingInAfterViewingAnonymouslyDoesNotCountTwice() throws Exception {
    Seed post = seed();
    UUID cookie = UUID.randomUUID();
    UUID reader = OwnerApi.author(database);
    view(null, cookie, post.postId());
    assertEquals(1, counts(post.postId())[0]);

    view(reader, cookie, post.postId());
    assertEquals(1, counts(post.postId())[0]);
    assertEquals(0, scalar("SELECT count(*) FROM post_views WHERE visitor_id = ?", "a_" + cookie));
    assertEquals(1, scalar("SELECT count(*) FROM post_views WHERE visitor_id = ?", "u_" + reader));
  }

  @Test
  void mergingWhenTheAccountAlreadyViewedTakesTheDuplicateBackOut() throws Exception {
    Seed post = seed();
    UUID cookie = UUID.randomUUID();
    UUID reader = OwnerApi.author(database);
    view(reader, null, post.postId());
    view(null, cookie, post.postId());
    assertEquals(2, counts(post.postId())[0]);

    view(reader, cookie, post.postId());
    assertEquals(1, counts(post.postId())[0]);
  }

  @Test
  void aReadNeedsDepthAndTimeAndFlipsOnce() throws Exception {
    Seed post = seed();
    longArticle(post.postId(), 440); // 120 s to read; half of that is 60 s
    UUID guest = UUID.randomUUID();
    view(null, guest, post.postId());

    // Deep scroll without time: skimmed, not read.
    assertEquals(200, progress(null, guest, post.postId(), 100, 15).statusCode());
    assertEquals(0, counts(post.postId())[1]);

    // Time without depth: idle tab, not read.
    UUID idle = UUID.randomUUID();
    for (int i = 0; i < 5; i++) {
      progress(null, idle, post.postId(), 10, 15);
      rewind(post.postId(), "a_" + idle);
    }
    assertEquals(0, counts(post.postId())[1]);

    // Enough time at depth: a read, counted once.
    for (int i = 0; i < 4; i++) {
      rewind(post.postId(), "a_" + guest);
      progress(null, guest, post.postId(), 100, 15);
    }
    assertEquals(1, counts(post.postId())[1]);
    for (int i = 0; i < 3; i++) {
      rewind(post.postId(), "a_" + guest);
      progress(null, guest, post.postId(), 100, 15);
    }
    assertEquals(1, counts(post.postId())[1]);
    assertEquals(
        1,
        scalar(
            "SELECT count(*) FROM post_engagement WHERE post_id = ? AND is_read", post.postId()));
  }

  @Test
  void aVisitorsFirstPingIsCappedButLaterPingsMayCarryThirtySeconds() throws Exception {
    Seed post = seed();
    UUID guest = UUID.randomUUID();
    // Nothing earlier to measure against, so a first ping claiming a minute is cut to 15 seconds.
    assertEquals(200, progress(null, guest, post.postId(), 10, 60).statusCode());
    assertEquals(
        15, scalar("SELECT active_seconds FROM post_engagement WHERE post_id = ?", post.postId()));
    // A ping 30 seconds on really did cover 30 seconds, so all of it counts.
    rewind(post.postId(), "a_" + guest, 30);
    progress(null, guest, post.postId(), 10, 30);
    assertEquals(
        45, scalar("SELECT active_seconds FROM post_engagement WHERE post_id = ?", post.postId()));
    // The same ping sent straight away is cut to what the clock allows.
    progress(null, guest, post.postId(), 10, 60);
    assertTrue(
        scalar("SELECT active_seconds FROM post_engagement WHERE post_id = ?", post.postId()) < 50);
  }

  @Test
  void theAnswerTellsThePageWhenTheArticleCountsAsRead() throws Exception {
    Seed post = seed(); // two words: any visible time at full depth is a read
    UUID guest = UUID.randomUUID();
    assertFalse(
        json.readTree(progress(null, guest, post.postId(), 30, 1).body()).path("read").asBoolean());
    assertTrue(
        json.readTree(progress(null, guest, post.postId(), 100, 1).body())
            .path("read")
            .asBoolean());
    // Once read, it stays read and the answer keeps saying so.
    assertTrue(
        json.readTree(progress(null, guest, post.postId(), 100, 1).body())
            .path("read")
            .asBoolean());
    assertEquals(1, counts(post.postId())[1]);
  }

  @Test
  void activeTimeCannotGrowFasterThanTheClock() throws Exception {
    Seed post = seed();
    longArticle(post.postId(), 440);
    UUID guest = UUID.randomUUID();
    for (int i = 0; i < 6; i++) {
      progress(null, guest, post.postId(), 100, 15);
    }
    // 15 s for the first ping, then at most elapsed time + 2 s each time.
    assertTrue(
        scalar("SELECT active_seconds FROM post_engagement WHERE post_id = ?", post.postId()) < 30);
    assertEquals(0, counts(post.postId())[1]);
  }

  @Test
  void scrollOnlyRises() throws Exception {
    Seed post = seed();
    UUID guest = UUID.randomUUID();
    progress(null, guest, post.postId(), 80, 0);
    progress(null, guest, post.postId(), 20, 0);
    assertEquals(
        80,
        scalar("SELECT max_scroll_percent FROM post_engagement WHERE post_id = ?", post.postId()));
  }

  @Test
  void readsAreVisibleOnlyToTheAuthor() throws Exception {
    Seed post = seed();
    UUID guest = UUID.randomUUID();
    view(null, guest, post.postId());
    progress(null, guest, post.postId(), 100, 5);
    flush();

    var asGuest = counts(null, post.postId());
    assertEquals(1, asGuest.path("uniqueViews").asInt());
    assertTrue(asGuest.path("reads").isNull() || asGuest.path("reads").isMissingNode());

    var asOther = counts(OwnerApi.author(database), post.postId());
    assertTrue(asOther.path("reads").isNull() || asOther.path("reads").isMissingNode());

    var asAuthor = counts(post.authorId(), post.postId());
    assertEquals(1, asAuthor.path("uniqueViews").asInt());
    assertEquals(1, asAuthor.path("reads").asInt());
  }

  @Test
  void inputIsValidatedAndIdentityIsRequired() throws Exception {
    Seed post = seed();
    UUID guest = UUID.randomUUID();
    assertEquals(422, progress(null, guest, post.postId(), 101, 0).statusCode());
    assertEquals(422, progress(null, guest, post.postId(), -1, 0).statusCode());
    assertEquals(422, progress(null, guest, post.postId(), 50, 61).statusCode());
    // Neither an account nor a visitor id: refused.
    assertEquals(401, view(null, null, post.postId()).statusCode());
    // A visitor id is accepted only for the two write routes.
    try (var http = HttpClient.newHttpClient()) {
      var like =
          http.send(
              EngagementApi.visit(
                  base, key, null, guest, "PUT", "/posts/" + post.postId() + "/like", null),
              BodyHandlers.ofString());
      assertEquals(401, like.statusCode());
    }
  }

  @Test
  void unpublishedArticlesAreNotFound() throws Exception {
    assertEquals(404, view(null, UUID.randomUUID(), UUID.randomUUID()).statusCode());
  }

  @Test
  void aVisitorIsRateLimited() throws Exception {
    Seed post = seed();
    UUID guest = UUID.randomUUID();
    int limited = 0;
    for (int i = 0; i < 130; i++) {
      if (view(null, guest, post.postId()).statusCode() == 429) {
        limited++;
      }
    }
    assertTrue(limited > 0);
  }

  @Test
  void aVisitorWhoOnlySendsProgressIsCountedAsViewedAtOnce() throws Exception {
    Seed post = seed();
    // As after deleting the cookie and reloading the same tab: no view request, only pings.
    assertEquals(200, progress(null, UUID.randomUUID(), post.postId(), 60, 5).statusCode());
    assertEquals(
        1, rawScalar("SELECT unique_views FROM post_stats WHERE post_id = ?", post.postId()));
    assertEquals(1, rawScalar("SELECT count(*) FROM post_views WHERE post_id = ?", post.postId()));
    // ...while the reading itself is still only in memory.
    assertEquals(
        0, rawScalar("SELECT count(*) FROM post_engagement WHERE post_id = ?", post.postId()));
  }

  @Test
  void aVisitorWhoViewedFirstIsNotCountedAgainByTheirFirstPing() throws Exception {
    Seed post = seed();
    UUID guest = UUID.randomUUID();
    view(null, guest, post.postId());
    progress(null, guest, post.postId(), 60, 5);
    flush();
    assertEquals(1, counts(post.postId())[0]);
    assertEquals(1, rawScalar("SELECT count(*) FROM post_views WHERE post_id = ?", post.postId()));
  }

  @Test
  void progressIsHeldInMemoryUntilItIsWritten() throws Exception {
    Seed post = seed();
    assertEquals(200, progress(null, UUID.randomUUID(), post.postId(), 60, 5).statusCode());
    assertEquals(
        0, rawScalar("SELECT count(*) FROM post_engagement WHERE post_id = ?", post.postId()));
    assertEquals(1, buffer.unwritten());
    flush();
    assertEquals(
        1, rawScalar("SELECT count(*) FROM post_engagement WHERE post_id = ?", post.postId()));
    assertEquals(0, buffer.unwritten());
  }

  @Test
  void aViewCarriesDueProgressAlongButNotBeforeItIsDue() throws Exception {
    Seed post = seed();
    progress(null, UUID.randomUUID(), post.postId(), 60, 5);
    tick.addAndGet(60 * SECOND); // a minute since the last write: not due yet
    view(null, UUID.randomUUID(), post.postId());
    assertEquals(
        0, rawScalar("SELECT count(*) FROM post_engagement WHERE post_id = ?", post.postId()));
    tick.addAndGet(90 * SECOND); // two and a half minutes: due
    view(null, UUID.randomUUID(), post.postId());
    assertEquals(
        1, rawScalar("SELECT count(*) FROM post_engagement WHERE post_id = ?", post.postId()));
    assertEquals(0, buffer.unwritten());
  }

  @Test
  void aQuietBufferIsStillWrittenByTheFallback() throws Exception {
    buffer.useFallback(Duration.ofMillis(300));
    Seed post = seed();
    progress(null, UUID.randomUUID(), post.postId(), 60, 5);
    long deadline = System.nanoTime() + 5 * SECOND;
    while (rawScalar("SELECT count(*) FROM post_engagement WHERE post_id = ?", post.postId()) == 0
        && System.nanoTime() < deadline) {
      Thread.sleep(50);
    }
    assertEquals(
        1, rawScalar("SELECT count(*) FROM post_engagement WHERE post_id = ?", post.postId()));
  }

  @Test
  void oneMissingArticleDoesNotHoldBackTheRest() throws Exception {
    Seed post = seed();
    UUID missing = UUID.randomUUID();
    buffer.record(missing, "a_" + UUID.randomUUID(), "anon", 50, 5);
    progress(null, UUID.randomUUID(), post.postId(), 60, 5);
    assertEquals(2, buffer.unwritten());
    flush(); // must not throw
    assertEquals(
        1, rawScalar("SELECT count(*) FROM post_engagement WHERE post_id = ?", post.postId()));
    assertEquals(0, rawScalar("SELECT count(*) FROM post_engagement WHERE post_id = ?", missing));
    assertEquals(0, buffer.unwritten());
  }

  @Test
  void theAuthorSeesNewViewsAndReadsAtOnceWhenTheirCountsAreCached() throws Exception {
    Seed post = seed();
    var before = counts(post.authorId(), post.postId()); // primes the cache
    assertEquals(0, before.path("uniqueViews").asInt());
    assertEquals(0, before.path("reads").asInt());

    UUID guest = UUID.randomUUID();
    view(null, guest, post.postId());
    progress(null, guest, post.postId(), 100, 5); // a two-word article: read at once
    var during = counts(post.authorId(), post.postId()); // still before any flush
    assertEquals(1, during.path("uniqueViews").asInt());
    assertEquals(1, during.path("reads").asInt());

    flush();
    var after = counts(post.authorId(), post.postId());
    assertEquals(1, after.path("uniqueViews").asInt());
    assertEquals(1, after.path("reads").asInt());
  }

  @Test
  void anAuthorsOwnProgressIsNeverBuffered() throws Exception {
    Seed post = seed();
    assertEquals(200, progress(post.authorId(), null, post.postId(), 100, 5).statusCode());
    assertEquals(0, buffer.unwritten());
  }

  @Test
  void aGuestWhoSignsInHasTheirBufferedProgressWrittenBeforeTheMerge() throws Exception {
    Seed post = seed();
    UUID cookie = UUID.randomUUID();
    UUID reader = OwnerApi.author(database);
    progress(null, cookie, post.postId(), 100, 5); // buffered under the guest id
    view(reader, cookie, post.postId()); // signs in: flush, then merge
    assertEquals(
        0,
        rawScalar(
            "SELECT count(*) FROM post_engagement WHERE post_id = ? AND visitor_id = ?",
            post.postId(),
            "a_" + cookie));
    assertEquals(
        1,
        rawScalar(
            "SELECT count(*) FROM post_engagement WHERE post_id = ? AND visitor_id = ?",
            post.postId(),
            "u_" + reader));
    assertEquals(1, counts(post.postId())[0]);
    assertEquals(1, counts(post.postId())[1]);
  }

  // --- helpers ---

  private HttpResponse<String> view(UUID account, UUID visitor, UUID post) throws Exception {
    return send(account, visitor, "POST", "/posts/" + post + "/view", null);
  }

  private HttpResponse<String> progress(UUID account, UUID visitor, UUID post, int scroll, int secs)
      throws Exception {
    return send(
        account,
        visitor,
        "POST",
        "/posts/" + post + "/read-progress",
        "{\"scrollPercent\":" + scroll + ",\"activeSeconds\":" + secs + "}");
  }

  private HttpResponse<String> send(
      UUID account, UUID visitor, String method, String path, String body) throws Exception {
    try (var http = HttpClient.newHttpClient()) {
      return http.send(
          EngagementApi.visit(base, key, account, visitor, method, path, body),
          BodyHandlers.ofString());
    }
  }

  private static String fingerprint() {
    return UUID.randomUUID().toString().replace("-", "")
        + UUID.randomUUID().toString().replace("-", "");
  }

  /** A guest request whose id was minted by the BFF because no cookie came back. */
  private HttpResponse<String> cookieless(UUID post, String route, String fp, String body)
      throws Exception {
    return sendWith(
        null,
        UUID.randomUUID(),
        "\"vnew\":true,\"fp\":\"" + fp + "\"",
        "POST",
        "/posts/" + post + "/" + route,
        body);
  }

  private HttpResponse<String> sendWith(
      UUID account, UUID visitor, String extra, String method, String path, String body)
      throws Exception {
    try (var http = HttpClient.newHttpClient()) {
      return http.send(
          EngagementApi.visit(base, key, account, visitor, extra, method, path, body),
          BodyHandlers.ofString());
    }
  }

  private JsonNode counts(UUID account, UUID post) throws Exception {
    var response = send(account, null, "GET", "/posts/" + post + "/readership", null);
    assertEquals(200, response.statusCode());
    return json.readTree(response.body());
  }

  /** (unique views, reads) as the cached counters hold them. */
  private long[] counts(UUID post) throws SQLException {
    flush();
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement(
                "SELECT coalesce(max(unique_views), 0), coalesce(max(reads), 0) FROM post_stats WHERE post_id = ?")) {
      query.setObject(1, post);
      try (var rows = query.executeQuery()) {
        rows.next();
        return new long[] {rows.getLong(1), rows.getLong(2)};
      }
    }
  }

  private void longArticle(UUID post, int words) throws SQLException {
    String text = "word ".repeat(words).trim();
    try (var connection = database.getConnection();
        var update =
            connection.prepareStatement(
                "UPDATE publications SET blocks = CAST(? AS jsonb) WHERE post_id = ?")) {
      update.setString(
          1,
          "[{\"id\":\"654a101d-eaf4-4713-9b6d-7bfb51219c1d\",\"type\":\"text\",\"text\":\""
              + text
              + "\"}]");
      update.setObject(2, post);
      update.executeUpdate();
    }
  }

  /** Lets time pass for the buffer, so the next ping may carry that much active time. */
  private void rewind(UUID post, String visitor) {
    rewind(post, visitor, 60);
  }

  private void rewind(UUID post, String visitor, int seconds) {
    tick.addAndGet(seconds * SECOND);
  }

  private long scalar(String sql, Object... inputs) throws SQLException {
    flush();
    return rawScalar(sql, inputs);
  }

  /** Reads the database as it is, without writing what is buffered first. */
  private long rawScalar(String sql, Object... inputs) throws SQLException {
    try (var connection = database.getConnection();
        var query = connection.prepareStatement(sql)) {
      for (int i = 0; i < inputs.length; i++) {
        query.setObject(i + 1, inputs[i]);
      }
      try (var rows = query.executeQuery()) {
        rows.next();
        return rows.getLong(1);
      }
    }
  }

  private Seed seed() throws SQLException {
    try (var connection = database.getConnection()) {
      connection.setAutoCommit(false);
      Seed seed = AuthorPublishingFixtures.seedPublishedPost(connection);
      connection.commit();
      return seed;
    }
  }
}
