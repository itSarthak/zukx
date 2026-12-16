package com.zukx.features.readership;

import static com.zukx.shared.security.OwnerIdentity.viewer;

import com.zukx.features.readership.ReadershipService.Readership;
import com.zukx.features.readership.ReadershipService.Visitor;
import com.zukx.shared.security.ServiceIdentityFilter;
import io.vertx.ext.web.RoutingContext;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;
import java.sql.SQLException;
import java.util.UUID;

@Path("/api/v1/posts/{postId}")
@Produces(MediaType.APPLICATION_JSON)
public class ReadershipResource {
  @Inject ReadershipService readership;
  @Inject RoutingContext context;

  @POST
  @Path("/view")
  public ReadershipService.View view(
      @Context SecurityContext security, @PathParam("postId") UUID post) throws SQLException {
    return readership.view(visitor(security), post);
  }

  @POST
  @Path("/read")
  @Consumes(MediaType.APPLICATION_JSON)
  public Response read(
      @Context SecurityContext security, @PathParam("postId") UUID post, Claim body)
      throws SQLException {
    if (body == null) {
      throw new WebApplicationException(400);
    }
    var result =
        readership.read(
            visitor(security), post, body.scrollPercent(), body.activeSeconds(), body.start());
    return Response.status(result.read() ? 200 : 422).entity(result).build();
  }

  @GET
  @Path("/readership")
  public Readership counts(@Context SecurityContext security, @PathParam("postId") UUID post)
      throws SQLException {
    return readership.readership(viewer(security).orElse(null), post);
  }

  public record Claim(int scrollPercent, int activeSeconds, String start) {}

  private Visitor visitor(SecurityContext security) {
    String anonymous = context.get(ServiceIdentityFilter.VISITOR);
    return new Visitor(
        viewer(security).orElse(null), anonymous == null ? null : UUID.fromString(anonymous));
  }
}
