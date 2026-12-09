package com.zukx.features.engagement.api;

import static com.zukx.shared.security.OwnerIdentity.author;
import static com.zukx.shared.security.OwnerIdentity.viewer;

import com.zukx.features.engagement.service.LikeService;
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

@Path("/api/v1/posts/{postId}")
@Produces(MediaType.APPLICATION_JSON)
public class LikesResource {
  @Inject LikeService likes;

  @GET
  @Path("/engagement")
  public LikeService.Engagement engagement(
      @Context SecurityContext security, @PathParam("postId") UUID post) throws SQLException {
    return likes.engagement(viewer(security), post);
  }

  /** Who liked the article. Only its author may ask; everyone else gets a 404. */
  @GET
  @Path("/likes")
  public LikeService.Likers likers(
      @Context SecurityContext security,
      @PathParam("postId") UUID post,
      @QueryParam("cursor") String cursor,
      @QueryParam("limit") Integer limit)
      throws SQLException {
    return likes.likers(author(security), post, cursor, limit);
  }

  @PUT
  @Path("/like")
  public LikeService.LikeState like(
      @Context SecurityContext security, @PathParam("postId") UUID post) throws SQLException {
    return likes.set(author(security), post, true);
  }

  @DELETE
  @Path("/like")
  public LikeService.LikeState unlike(
      @Context SecurityContext security, @PathParam("postId") UUID post) throws SQLException {
    return likes.set(author(security), post, false);
  }
}
