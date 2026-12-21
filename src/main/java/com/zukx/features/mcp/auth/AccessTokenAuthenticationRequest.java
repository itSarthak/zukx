package com.zukx.features.mcp.auth;

import io.quarkus.security.identity.request.BaseAuthenticationRequest;

/** A presented personal access token, not yet checked. */
public class AccessTokenAuthenticationRequest extends BaseAuthenticationRequest {
  private final String token;

  AccessTokenAuthenticationRequest(String token) {
    this.token = token;
  }

  String token() {
    return token;
  }
}
