package com.zukx.features.identity;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

@Path("/api/v1/internal/auth/google")
@Produces(MediaType.APPLICATION_JSON)
public class GoogleAuthResource {
  @Inject GoogleIdentityService identity;

  @POST
  @Path("/start")
  public GoogleIdentityService.Started start() {
    return identity.start();
  }

  @POST
  @Path("/complete")
  @Consumes(MediaType.APPLICATION_JSON)
  public GoogleIdentityService.SignedIn complete(GoogleIdentityService.Callback callback)
      throws Exception {
    return identity.complete(callback);
  }
}
