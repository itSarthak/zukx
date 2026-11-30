package com.zukx.features.publishing;

import static com.zukx.shared.security.OwnerIdentity.author;

import com.zukx.features.posts.PostLifecycleService;
import com.zukx.shared.http.Revision;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;
import java.io.IOException;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;

@Path("/api/v1/me/posts/{postId}")
@Produces(MediaType.APPLICATION_JSON)
public class PublicationResource {
  @Inject PublicationService publications;
  @Inject PostLifecycleService lifecycle;

  @GET
  @Path("/publication")
  public Response get(
      @Context SecurityContext security,
      @PathParam("postId") UUID id,
      @QueryParam("suggestFor") String title)
      throws SQLException, IOException {
    UUID owner = author(security);
    if (title != null) {
      return Response.ok(Map.of("slug", publications.suggest(owner, id, title)))
          .header("Cache-Control", "no-store")
          .build();
    }
    return response(publications.get(owner, id));
  }

  @PUT
  @Path("/publication")
  @Consumes(MediaType.APPLICATION_JSON)
  public Response publish(
      @Context SecurityContext security,
      @PathParam("postId") UUID id,
      @HeaderParam("If-Match") String revision,
      Slug body)
      throws SQLException, IOException {
    return response(
        publications.publish(
            author(security), id, Revision.require(revision), body == null ? null : body.slug()));
  }

  @PATCH
  @Path("/slug")
  @Consumes(MediaType.APPLICATION_JSON)
  public Response move(
      @Context SecurityContext security,
      @PathParam("postId") UUID id,
      @HeaderParam("If-Match") String revision,
      Slug body)
      throws SQLException, IOException {
    return response(
        publications.move(
            author(security), id, Revision.require(revision), body == null ? null : body.slug()));
  }

  @DELETE
  @Path("/publication")
  public Response unpublish(
      @Context SecurityContext security,
      @PathParam("postId") UUID id,
      @HeaderParam("If-Match") String revision)
      throws SQLException, IOException {
    var draft =
        lifecycle.apply(
            author(security),
            id,
            Revision.require(revision),
            PostLifecycleService.Action.UNPUBLISH);
    return Response.ok(draft).tag(Revision.tag(draft.revision())).build();
  }

  private static Response response(PublicationService.Snapshot snapshot) {
    return Response.ok(snapshot)
        .tag(Revision.tag(snapshot.revision()))
        .header("Cache-Control", "no-store")
        .build();
  }

  public record Slug(String slug) {}
}
