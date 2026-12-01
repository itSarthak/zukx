package com.zukx.features.onboarding;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.SecurityContext;
import java.sql.SQLException;
import java.util.UUID;

@Path("/api/v1/me")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
public class OnboardingResource {
  @Inject OnboardingService onboarding;

  @GET
  public OnboardingService.Profile profile(@Context SecurityContext security) throws SQLException {
    return onboarding.profile(author(security));
  }

  @PATCH
  @Path("/onboarding")
  public OnboardingService.Profile save(
      @Context SecurityContext security, OnboardingService.Step update) throws SQLException {
    return onboarding.save(author(security), update);
  }

  @GET
  @Path("/handle")
  public HandleAvailability checkHandle(
      @Context SecurityContext security, @QueryParam("handle") String handle) throws SQLException {
    return new HandleAvailability(onboarding.isHandleAvailable(author(security), handle));
  }

  @POST
  @Path("/handle")
  public OnboardingService.Profile claim(@Context SecurityContext security, Handle request)
      throws SQLException {
    return onboarding.claim(author(security), request == null ? null : request.handle());
  }

  @POST
  @Path("/onboarding/sample-complete")
  public OnboardingService.Profile complete(@Context SecurityContext security) throws SQLException {
    return onboarding.completeSample(author(security));
  }

  private static UUID author(SecurityContext security) {
    return UUID.fromString(security.getUserPrincipal().getName());
  }

  public record Handle(String handle) {}

  public record HandleAvailability(boolean available) {}
}
