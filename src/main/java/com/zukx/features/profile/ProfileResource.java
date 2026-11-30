package com.zukx.features.profile;

import static com.zukx.shared.security.OwnerIdentity.author;

import com.fasterxml.jackson.databind.JsonNode;
import com.zukx.features.onboarding.OnboardingService.Profile;
import com.zukx.features.reader.ReaderQueries;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.SecurityContext;
import java.sql.SQLException;

@Path("/api/v1/me")
@Produces(MediaType.APPLICATION_JSON)
public class ProfileResource {
  @Inject ProfileService profiles;
  @Inject ReaderQueries reader;

  @PATCH
  @Path("/profile")
  @Consumes(MediaType.APPLICATION_JSON)
  public Profile profile(@Context SecurityContext security, JsonNode update) throws SQLException {
    return profiles.update(author(security), update);
  }

  @PATCH
  @Path("/visibility")
  @Consumes(MediaType.APPLICATION_JSON)
  public Profile visibility(@Context SecurityContext security, ProfileService.Visibility update)
      throws SQLException {
    return profiles.visibility(author(security), update);
  }

  @GET
  @Path("/wall-preview")
  public ReaderQueries.Wall preview(
      @Context SecurityContext security,
      @QueryParam("tag") String tag,
      @QueryParam("cursor") String cursor)
      throws SQLException {
    return reader.wallPreview(author(security), tag, cursor);
  }
}
