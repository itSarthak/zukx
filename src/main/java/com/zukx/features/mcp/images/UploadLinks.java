package com.zukx.features.mcp.images;

import com.zukx.features.mcp.McpToolFailure;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The one-time upload links that are still unused. Each is 32 random bytes, kept only as its hash,
 * good for ten minutes and one use. They live in memory, which is right for one instance: after a
 * restart an agent asks for a new one. Expired entries are dropped when the map is next used.
 */
@ApplicationScoped
public class UploadLinks {
  private static final Duration LIFETIME = Duration.ofMinutes(10);
  private static final int PER_ACCOUNT = 5;
  private static final int TOTAL = 1_000;

  private final SecureRandom random = new SecureRandom();
  private final Map<String, Link> open = new HashMap<>();
  private final InstantSource clock;

  @Inject
  public UploadLinks() {
    this(InstantSource.system());
  }

  /** Test seam. */
  UploadLinks(InstantSource clock) {
    this.clock = clock;
  }

  record Link(UUID account, UUID tokenId, Instant expiresAt) {}

  public record Issued(String secret, Instant expiresAt) {}

  public synchronized Issued issue(UUID account, UUID tokenId) {
    Instant now = clock.instant();
    open.values().removeIf(link -> !now.isBefore(link.expiresAt()));
    if (open.values().stream().filter(link -> link.account().equals(account)).count()
        >= PER_ACCOUNT) {
      throw new McpToolFailure(
          "TOO_MANY_UPLOAD_LINKS",
          "You already have "
              + PER_ACCOUNT
              + " unused upload links. Use one, or wait up to "
              + LIFETIME.toMinutes()
              + " minutes for them to expire.");
    }
    if (open.size() >= TOTAL) {
      throw new McpToolFailure(
          "TOO_MANY_UPLOAD_LINKS", "ZUKX is busy with uploads. Try again in a few minutes.");
    }
    var bytes = new byte[32];
    random.nextBytes(bytes);
    String secret = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    Instant expiresAt = now.plus(LIFETIME);
    open.put(hash(secret), new Link(account, tokenId, expiresAt));
    return new Issued(secret, expiresAt);
  }

  /** Whether the link could be used now, without using it. */
  synchronized boolean isOpen(String secret) {
    return secret != null && live(open.get(hash(secret))).isPresent();
  }

  /** Takes the link: whoever calls first gets it, and nobody after. */
  synchronized Optional<Link> consume(String secret) {
    return secret == null ? Optional.empty() : live(open.remove(hash(secret)));
  }

  private Optional<Link> live(Link link) {
    return Optional.ofNullable(link).filter(found -> clock.instant().isBefore(found.expiresAt()));
  }

  private static String hash(String secret) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }
}
