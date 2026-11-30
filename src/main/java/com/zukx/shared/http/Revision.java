package com.zukx.shared.http;

import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.EntityTag;

public final class Revision {
  private Revision() {}

  public static EntityTag tag(long value) {
    return new EntityTag("revision-" + value);
  }

  public static long require(String value) {
    if (value == null || value.isBlank()) {
      throw new WebApplicationException(428);
    }
    if (!value.matches("\"revision-[1-9][0-9]{0,18}\"")) {
      throw new WebApplicationException(412);
    }
    try {
      return Long.parseLong(value.substring(10, value.length() - 1));
    } catch (NumberFormatException invalid) {
      throw new WebApplicationException(412);
    }
  }
}
