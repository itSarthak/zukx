package com.zukx.features.engagement.service;

import com.zukx.features.engagement.api.EngagementErrors;
import jakarta.enterprise.context.ApplicationScoped;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * The signed "mark all as read" boundary. A list response carries a token naming the newest
 * notification the reader was shown; read-all marks only up to it, so something that arrives while
 * the inbox is open stays unread. The HMAC covers {@code recipientId|seq|expiresAt}, so a token
 * cannot be forged, extended, or replayed for another account.
 */
@ApplicationScoped
public class NotificationBoundary {
  public static final Duration LIFETIME = Duration.ofMinutes(15);
  private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();

  private final String secret;

  public NotificationBoundary(
      @ConfigProperty(name = "zukx.notifications.boundary-secret") String secret) {
    this.secret = secret;
  }

  public String issue(UUID recipient, long seq) {
    return issue(recipient, seq, Instant.now().plus(LIFETIME));
  }

  public String issue(UUID recipient, long seq, Instant expires) {
    String payload =
        ENCODER.encodeToString(
            (seq + "|" + expires.getEpochSecond()).getBytes(StandardCharsets.US_ASCII));
    return payload + "." + ENCODER.encodeToString(sign(recipient, seq, expires.getEpochSecond()));
  }

  /**
   * Returns the boundary sequence, or throws {@code 422} for any invalid, expired, or foreign
   * token.
   */
  public long verify(UUID recipient, String token) {
    if (token == null
        || token.length() > 256
        || !token.matches("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")) {
      throw invalid();
    }
    try {
      var parts = token.split("\\.", 2);
      var fields = decode(parts[0]);
      long seq = Long.parseLong(fields[0]);
      long expires = Long.parseLong(fields[1]);
      byte[] provided = Base64.getUrlDecoder().decode(parts[1]);
      if (!MessageDigest.isEqual(sign(recipient, seq, expires), provided)
          || Instant.now().getEpochSecond() >= expires) {
        throw invalid();
      }
      return seq;
    } catch (IllegalArgumentException | ArrayIndexOutOfBoundsException malformed) {
      throw invalid();
    }
  }

  /** The expiry encoded in a token, without verifying it. */
  public Instant expiry(String token) {
    return Instant.ofEpochSecond(Long.parseLong(decode(token.split("\\.", 2)[0])[1]));
  }

  private static String[] decode(String payload) {
    return new String(Base64.getUrlDecoder().decode(payload), StandardCharsets.US_ASCII)
        .split("\\|", -1);
  }

  private static RuntimeException invalid() {
    return EngagementErrors.invalid("through", "Reload your notifications and try again.");
  }

  private byte[] sign(UUID recipient, long seq, long expires) {
    if (secret == null || secret.length() < 32) {
      throw new IllegalStateException(
          "A notification boundary secret of at least 32 characters is required");
    }
    try {
      var mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
      return mac.doFinal(
          (recipient + "|" + seq + "|" + expires).getBytes(StandardCharsets.US_ASCII));
    } catch (GeneralSecurityException unavailable) {
      throw new IllegalStateException(unavailable);
    }
  }
}
