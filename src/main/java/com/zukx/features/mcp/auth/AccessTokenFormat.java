package com.zukx.features.mcp.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.regex.Pattern;

/** A token is {@code zkx_pat_} followed by 32 random bytes in unpadded base64url. */
public final class AccessTokenFormat {
  private static final String PREFIX = "zkx_pat_";
  private static final Pattern SHAPE = Pattern.compile(PREFIX + "[A-Za-z0-9_-]{43}");
  private static final int DISPLAY_LENGTH = PREFIX.length() + 4;
  private static final SecureRandom RANDOM = new SecureRandom();

  private AccessTokenFormat() {}

  static String generate() {
    byte[] secret = new byte[32];
    RANDOM.nextBytes(secret);
    return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
  }

  static boolean wellFormed(String token) {
    return token != null && SHAPE.matcher(token).matches();
  }

  /** The part that is safe to show again so the owner can recognise a token. */
  static String displayPrefix(String token) {
    return token.substring(0, DISPLAY_LENGTH);
  }

  static byte[] hash(String token) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException("SHA-256 is unavailable", unavailable);
    }
  }
}
