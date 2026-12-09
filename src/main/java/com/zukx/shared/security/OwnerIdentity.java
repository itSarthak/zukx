package com.zukx.shared.security;

import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.SecurityContext;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

public final class OwnerIdentity {
  private static final Pattern ID = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");

  private OwnerIdentity() {}

  /** The signed-in account, or empty for a guest request relayed by the BFF. */
  public static Optional<UUID> viewer(SecurityContext security) {
    String name = security.getUserPrincipal() == null ? "" : security.getUserPrincipal().getName();
    return ID.matcher(name).matches() ? Optional.of(UUID.fromString(name)) : Optional.empty();
  }

  /** The signed-in account; a guest assertion has none, so it gets a plain 401, not a 500. */
  public static UUID author(SecurityContext security) {
    return viewer(security).orElseThrow(() -> new WebApplicationException(401));
  }
}
