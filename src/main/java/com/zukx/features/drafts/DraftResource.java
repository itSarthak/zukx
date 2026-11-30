package com.zukx.features.drafts;

import static com.zukx.shared.security.OwnerIdentity.author;

import com.fasterxml.jackson.databind.JsonNode;
import com.zukx.shared.http.Revision;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;
import java.io.IOException;
import java.sql.SQLException;
import java.util.UUID;

@Path("/api/v1/me/posts/{postId}/draft")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
public class DraftResource {
  @Inject DraftService drafts;

  @PATCH
  public Response patch(
      @Context SecurityContext security,
      @PathParam("postId") UUID post,
      @HeaderParam("If-Match") String revision,
      JsonNode request)
      throws SQLException, IOException {
    return apply(security, post, revision, request, false);
  }

  @PUT
  public Response replace(
      @Context SecurityContext security,
      @PathParam("postId") UUID post,
      @HeaderParam("If-Match") String revision,
      JsonNode request)
      throws SQLException, IOException {
    return apply(security, post, revision, request, true);
  }

  private Response apply(
      SecurityContext security, UUID post, String revision, JsonNode request, boolean replacement)
      throws SQLException, IOException {
    var saved =
        drafts.save(author(security), post, Revision.require(revision), request, replacement);
    return Response.ok(saved).tag(Revision.tag(saved.revision())).build();
  }
}
