package com.zukx.shared.security;

import jakarta.ws.rs.core.SecurityContext;
import java.util.UUID;

public final class OwnerIdentity {
  private OwnerIdentity() {}

  public static UUID author(SecurityContext security) {
    return UUID.fromString(security.getUserPrincipal().getName());
  }
}
