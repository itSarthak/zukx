package com.zukx.features.engagement.api;

import static com.zukx.shared.security.OwnerIdentity.author;

import com.zukx.features.engagement.service.BookmarkService;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.SecurityContext;
import java.sql.SQLException;
import java.util.UUID;

/** The account in the service assertion owns every row; no route accepts an account id. */
@Path("/api/v1/me/bookmarks")
@Produces(MediaType.APPLICATION_JSON)
public class BookmarksResource {
  @Inject BookmarkService bookmarks;

  @GET
  public BookmarkService.Page list(
      @Context SecurityContext security,
      @QueryParam("filter") String filter,
      @QueryParam("cursor") String cursor,
      @QueryParam("limit") Integer limit)
      throws SQLException {
    return bookmarks.list(author(security), filter, cursor, limit);
  }

  @PUT
  @Path("/{postId}")
  public BookmarkService.State save(
      @Context SecurityContext security, @PathParam("postId") UUID post) throws SQLException {
    return bookmarks.set(author(security), post, true);
  }

  @DELETE
  @Path("/{postId}")
  public BookmarkService.State remove(
      @Context SecurityContext security, @PathParam("postId") UUID post) throws SQLException {
    return bookmarks.set(author(security), post, false);
  }
}
