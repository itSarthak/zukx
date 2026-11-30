package com.zukx.shared.http;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.WebApplicationException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@ApplicationScoped
public class CursorCodec {
  private final String secret;

  public CursorCodec(@ConfigProperty(name = "zukx.cursor.secret") String secret) {
    this.secret = secret;
  }

  public String encode(UUID author, String tag, Position position) {
    String payload =
        Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(
                (author + "|" + tag + "|" + position.date() + "|" + position.id())
                    .getBytes(StandardCharsets.US_ASCII));
    return payload + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(sign(payload));
  }

  public Position decode(String value, UUID author, String tag) {
    if (value == null) {
      return null;
    }
    if (value.length() > 512 || !value.matches("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")) {
      throw new WebApplicationException(422);
    }
    try {
      var parts = value.split("\\.", 2);
      var base64 = Base64.getUrlDecoder();
      if (MessageDigest.isEqual(sign(parts[0]), base64.decode(parts[1]))) {
        var fields =
            new String(base64.decode(parts[0]), StandardCharsets.US_ASCII).split("\\|", -1);
        if (fields.length == 4 && fields[0].equals(author.toString()) && fields[1].equals(tag)) {
          return new Position(OffsetDateTime.parse(fields[2]), UUID.fromString(fields[3]));
        }
      }
    } catch (IllegalArgumentException | DateTimeParseException invalid) {
      throw new WebApplicationException(422);
    }
    throw new WebApplicationException(422);
  }

  private byte[] sign(String payload) {
    if (secret.length() < 32) {
      throw new IllegalStateException(
          "A cursor signing secret of at least 32 characters is required");
    }
    try {
      var mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
      return mac.doFinal(payload.getBytes(StandardCharsets.US_ASCII));
    } catch (GeneralSecurityException failure) {
      throw new IllegalStateException("Cursor signing unavailable", failure);
    }
  }

  public record Position(OffsetDateTime date, UUID id) {}
}
