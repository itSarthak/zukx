package com.zukx.support;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public final class AuthorPublishingFixtures {
  private AuthorPublishingFixtures() {}

  public static String serviceAssertion(String key, String audience, String authorId)
      throws GeneralSecurityException {
    return serviceAssertion(key, audience, authorId, null);
  }

  /** An assertion that may also carry the signed anonymous visitor id (the {@code vid} claim). */
  public static String serviceAssertion(
      String key, String audience, String authorId, String visitorId)
      throws GeneralSecurityException {
    return serviceAssertion(key, audience, authorId, visitorId, "");
  }

  /** {@code extraClaims} is raw JSON members such as {@code "vnew":true,"fp":"..."}, or empty. */
  public static String serviceAssertion(
      String key, String audience, String authorId, String visitorId, String extraClaims)
      throws GeneralSecurityException {
    long now = Instant.now().getEpochSecond();
    String subject = authorId == null ? "" : "\"sub\":\"" + authorId + "\",";
    String visitor = visitorId == null ? "" : "\"vid\":\"" + visitorId + "\",";
    String claims =
        """
        {"iss":"zukx-frontend","aud":"%s",%s%s%s"iat":%d,"exp":%d}
        """
            .formatted(
                audience,
                subject,
                visitor,
                extraClaims.isEmpty() ? "" : extraClaims + ",",
                now,
                now + 45);
    String payload = encode("{\"alg\":\"HS256\",\"typ\":\"JWT\"}") + "." + encode(claims);
    var mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
    return payload
        + "."
        + Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.US_ASCII)));
  }

  public static Seed seedPublishedPost(Connection database) throws SQLException {
    if (database.getAutoCommit()) {
      throw new IllegalArgumentException("Seed fixtures inside a transaction");
    }

    UUID author = UUID.randomUUID();
    UUID post = UUID.randomUUID();
    UUID asset = UUID.randomUUID();
    String handle = "fixture-" + author.toString().substring(0, 12);
    String slug = "fixture-post";
    String article =
        """
        [{"id":"654a101d-eaf4-4713-9b6d-7bfb51219c1d","type":"text","text":"Fixture excerpt"}]
        """;
    execute(
        database,
        """
        INSERT INTO authors (id, email, google_subject, handle, first_name, referral_source,
                             setup_step, sample_completed)
        VALUES (?, ?, ?, ?, 'Fixture', 'Test', 5, true)
        """,
        author,
        handle + "@example.test",
        "fixture-" + author,
        handle);
    execute(
        database,
        """
        INSERT INTO assets (id, owner_author_id, storage_key, mime_type, size_bytes)
        VALUES (?, ?, ?, 'image/png', 128)
        """,
        asset,
        author,
        "fixtures/" + asset);
    execute(
        database,
        """
        INSERT INTO posts (id, author_id, slug, first_published_at) VALUES (?, ?, ?, now())
        """,
        post,
        author,
        slug);
    execute(database, "INSERT INTO post_slug_claims VALUES (?, ?, ?)", author, slug, post);
    execute(
        database,
        """
        INSERT INTO working_drafts (post_id, author_id, title, description, blocks, thumbnail_asset_id)
        VALUES (?, ?, 'Fixture post', 'Fixture description', CAST(? AS jsonb), ?)
        """,
        post,
        author,
        article,
        asset);
    execute(
        database,
        """
        INSERT INTO publications (post_id, author_id, source_revision, title, description,
                                  blocks, summary, cover_asset_id, reader_theme_code,
                                  wide, content_format_version)
        VALUES (?, ?, 1, 'Fixture post', 'Fixture description', CAST(? AS jsonb), 'Fixture excerpt',
                ?, 1, false, 1)
        """,
        post,
        author,
        article,
        asset);
    return new Seed(author, post, asset, handle, slug);
  }

  private static void execute(Connection database, String sql, Object... inputs)
      throws SQLException {
    try (var statement = database.prepareStatement(sql)) {
      for (int i = 0; i < inputs.length; i++) {
        statement.setObject(i + 1, inputs[i]);
      }
      statement.executeUpdate();
    }
  }

  private static String encode(String part) {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(part.getBytes(StandardCharsets.UTF_8));
  }

  public record Seed(UUID authorId, UUID postId, UUID assetId, String handle, String slug) {}
}
