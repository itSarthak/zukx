package com.zukx.features.readership;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@ApplicationScoped
class ReadStartToken {
  static final long LIFETIME_SECONDS = 6 * 60 * 60;
  private static final String ALGORITHM = "HmacSHA256";
  private static final Base64.Encoder ENCODE = Base64.getUrlEncoder().withoutPadding();
  private static final Base64.Decoder DECODE = Base64.getUrlDecoder();
  private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]{43}");
  private final SecretKeySpec key;

  record Start(UUID post, String visitor, long issuedAt) {}

  @Inject
  ReadStartToken(@ConfigProperty(name = "zukx.auth.service-signing-secret") String secret) {
    var serviceKey = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), ALGORITHM);
    key = new SecretKeySpec(hmac(serviceKey, "read-start"), ALGORITHM);
  }

  String issue(UUID post, String visitor, long issuedAt) {
    String payload = post + ":" + visitor + ":" + issuedAt;
    String encoded = ENCODE.encodeToString(payload.getBytes(StandardCharsets.US_ASCII));
    return encoded + "." + ENCODE.encodeToString(hmac(key, encoded));
  }

  Start verify(String token) {
    if (token == null || token.length() > 180 || !TOKEN.matcher(token).matches()) {
      return null;
    }
    int separator = token.indexOf('.');
    String payload = token.substring(0, separator);
    try {
      if (!MessageDigest.isEqual(
          hmac(key, payload), DECODE.decode(token.substring(separator + 1)))) {
        return null;
      }
      String[] parts = new String(DECODE.decode(payload), StandardCharsets.US_ASCII).split(":");
      return parts.length == 3
          ? new Start(UUID.fromString(parts[0]), parts[1], Long.parseLong(parts[2]))
          : null;
    } catch (IllegalArgumentException invalid) {
      return null;
    }
  }

  private static byte[] hmac(SecretKeySpec secret, String value) {
    try {
      var mac = Mac.getInstance(ALGORITHM);
      mac.init(secret);
      return mac.doFinal(value.getBytes(StandardCharsets.US_ASCII));
    } catch (GeneralSecurityException failure) {
      throw new IllegalStateException(failure);
    }
  }
}
