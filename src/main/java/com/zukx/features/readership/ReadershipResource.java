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
import java.util.Optional;
import java.util.UUID;

@Path("/api/v1/posts/{postId}")
@Produces(MediaType.APPLICATION_JSON)
public class ReadershipResource {
  @Inject ReadershipService readership;
  @Inject RoutingContext context;

  /** Records that this visitor opened the article. Repeat visits never add a unique view. */
  @POST
  @Path("/view")
  public Response view(@Context SecurityContext security, @PathParam("postId") UUID post)
      throws SQLException {
    readership.view(visitor(security), post);
    return Response.noContent().build();
  }

  /**
   * Adds reading progress: the deepest scroll so far and the seconds the tab was in focus. The
   * answer says whether the article now counts as read, so the page can stop reporting.
   */
  @POST
  @Path("/read-progress")
  @Consumes(MediaType.APPLICATION_JSON)
  public ProgressResult progress(
      @Context SecurityContext security, @PathParam("postId") UUID post, Progress body)
      throws SQLException {
    if (body == null) {
      throw new WebApplicationException(400);
    }
    boolean read =
        readership.progress(visitor(security), post, body.scrollPercent(), body.activeSeconds());
    return new ProgressResult(read);
  }

  /** Unique views for everyone; reads only when the caller is the article's author. */
  @GET
  @Path("/readership")
  public Readership counts(@Context SecurityContext security, @PathParam("postId") UUID post)
      throws SQLException {
    return readership.readership(viewer(security), post);
  }

  public record Progress(int scrollPercent, int activeSeconds) {}

  public record ProgressResult(boolean read) {}

  private Visitor visitor(SecurityContext security) {
    Optional<UUID> account = viewer(security);
    Optional<UUID> anonymous =
        Optional.ofNullable(context.<String>get(ServiceIdentityFilter.VISITOR))
            .map(UUID::fromString);
    if (account.isEmpty() && anonymous.isEmpty()) {
      throw new WebApplicationException(401);
    }
    boolean fresh = "true".equals(context.<String>get(ServiceIdentityFilter.VISITOR_FRESH));
    Optional<String> fingerprint =
        Optional.ofNullable(context.<String>get(ServiceIdentityFilter.VISITOR_FINGERPRINT));
    return new Visitor(account, anonymous, fresh, fingerprint);
  }
}
