package com.zukx.features.posts;

import static com.zukx.shared.security.OwnerIdentity.author;

import com.zukx.features.publishing.PublicationService;
import com.zukx.shared.http.Revision;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;
import java.io.IOException;
import java.sql.SQLException;
import java.util.UUID;

@Path("/api/v1/me/posts")
@Produces(MediaType.APPLICATION_JSON)
public class PostResource {
  @Inject PostService posts;
  @Inject PublicationService publications;
  @Inject PostLifecycleService lifecycle;
  @Inject FeaturedPostService featured;

  @GET
  public PostService.Page list(
      @Context SecurityContext security, @QueryParam("cursor") String cursor) throws SQLException {
    return posts.list(author(security), cursor);
  }

  @POST
  @Consumes(MediaType.APPLICATION_JSON)
  public Response create(
      @Context SecurityContext security, @HeaderParam("If-Match") String revision, Create request)
      throws SQLException, IOException {
    if (request == null || request.id() == null || request.id().equals(request.copyFrom())) {
      throw new WebApplicationException(422);
    }
    long sourceRevision = request.copyFrom() == null ? 0 : Revision.require(revision);
    return response(
        posts.create(author(security), request.id(), request.copyFrom(), sourceRevision));
  }

  @GET
  @Path("/{id}")
  public Response get(@Context SecurityContext security, @PathParam("id") UUID id)
      throws SQLException, IOException {
    var detail = publications.postDetail(author(security), id);
    return Response.ok(detail).tag(Revision.tag(detail.draft().revision())).build();
  }

  @POST
  @Path("/{id}/archive")
  public Response archive(
      @Context SecurityContext security,
      @PathParam("id") UUID id,
      @HeaderParam("If-Match") String revision)
      throws SQLException, IOException {
    return transition(security, id, revision, PostLifecycleService.Action.ARCHIVE);
  }

  @POST
  @Path("/{id}/restore")
  public Response restore(
      @Context SecurityContext security,
      @PathParam("id") UUID id,
      @HeaderParam("If-Match") String revision)
      throws SQLException, IOException {
    return transition(security, id, revision, PostLifecycleService.Action.RESTORE);
  }

  @DELETE
  @Path("/{id}")
  public Response delete(
      @Context SecurityContext security,
      @PathParam("id") UUID id,
      @HeaderParam("If-Match") String revision)
      throws SQLException, IOException {
    lifecycle.apply(
        author(security), id, Revision.require(revision), PostLifecycleService.Action.DELETE);
    return Response.noContent().build();
  }

  @PUT
  @Path("/{id}/featured-position")
  @Consumes(MediaType.APPLICATION_JSON)
  public Response featuredPosition(
      @Context SecurityContext security,
      @PathParam("id") UUID id,
      @HeaderParam("If-Match") String revision,
      FeaturedPositionRequest request)
      throws SQLException {
    long expectedRevision = Revision.require(revision);
    if (request == null) {
      throw new WebApplicationException(422);
    }
    var result =
        featured.setPosition(
            author(security),
            id,
            expectedRevision,
            request.position(),
            request.expectedOccupantId());
    return Response.ok(result).tag(Revision.tag(result.revision())).build();
  }

  private Response transition(
      SecurityContext security, UUID id, String revision, PostLifecycleService.Action action)
      throws SQLException, IOException {
    return response(lifecycle.apply(author(security), id, Revision.require(revision), action));
  }

  private static Response response(PostService.Draft draft) {
    return Response.ok(draft).tag(Revision.tag(draft.revision())).build();
  }

  public record Create(UUID id, UUID copyFrom) {}

  public record FeaturedPositionRequest(Integer position, UUID expectedOccupantId) {}
}
