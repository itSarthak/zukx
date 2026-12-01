package com.zukx.shared.http;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Response;

@Path("/api/v1/health/live")
public class HealthResource {
  @GET
  public Response live() {
    return Response.noContent().build();
  }
}
