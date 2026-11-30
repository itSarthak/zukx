package com.zukx.features.posts;

import static com.zukx.shared.security.OwnerIdentity.author;

import com.zukx.shared.http.Revision;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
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

  @GET
  public PostService.Page list(
      @Context SecurityContext security, @QueryParam("cursor") String cursor) throws SQLException {
    return posts.list(author(security), cursor);
  }

  @POST
  @Consumes(MediaType.APPLICATION_JSON)
  public Response create(@Context SecurityContext security, Create request)
      throws SQLException, IOException {
    if (request == null || request.id() == null) {
      throw new WebApplicationException(422);
    }
    PostService.Draft draft = posts.create(author(security), request.id());
    return Response.ok(draft).tag(Revision.tag(draft.revision())).build();
  }

  @GET
  @Path("/{id}")
  public Response get(@Context SecurityContext security, @PathParam("id") UUID id)
      throws SQLException, IOException {
    PostService.Draft draft = posts.get(author(security), id);
    return Response.ok(draft).tag(Revision.tag(draft.revision())).build();
  }

  public record Create(UUID id) {}
}
