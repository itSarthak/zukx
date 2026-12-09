package com.zukx.features.engagement.api;

import static com.zukx.shared.security.OwnerIdentity.author;
import static com.zukx.shared.security.OwnerIdentity.viewer;

import com.fasterxml.jackson.databind.JsonNode;
import com.zukx.features.engagement.service.CommentService;
import com.zukx.features.engagement.service.LikeService;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;
import java.sql.SQLException;
import java.util.UUID;

@Path("/api/v1/posts/{postId}/comments")
@Produces(MediaType.APPLICATION_JSON)
public class CommentsResource {
  @Inject CommentService comments;

  @GET
  public CommentService.Page list(
      @Context SecurityContext security,
      @PathParam("postId") UUID post,
      @QueryParam("parentId") UUID parent,
      @QueryParam("cursor") String cursor,
      @QueryParam("limit") Integer limit)
      throws SQLException {
    return comments.list(viewer(security), post, parent, cursor, limit);
  }

  @POST
  @Consumes(MediaType.APPLICATION_JSON)
  public Response create(
      @Context SecurityContext security, @PathParam("postId") UUID post, JsonNode body)
      throws SQLException {
    UUID id = uuid(body, "id", true);
    UUID parent = uuid(body, "parentId", false);
    JsonNode text = body == null ? null : body.get("body");
    var result =
        comments.create(
            author(security),
            post,
            id,
            parent,
            text != null && text.isTextual() ? text.asText() : null);
    return Response.status(result.created() ? 201 : 200).entity(result.comment()).build();
  }

  @DELETE
  @Path("/{id}")
  public CommentService.Comment delete(
      @Context SecurityContext security, @PathParam("postId") UUID post, @PathParam("id") UUID id)
      throws SQLException {
    return comments.delete(author(security), post, id);
  }

  @GET
  @Path("/{id}/context")
  public CommentService.Context context(
      @Context SecurityContext security, @PathParam("postId") UUID post, @PathParam("id") UUID id)
      throws SQLException {
    return comments.context(viewer(security), post, id);
  }

  @PUT
  @Path("/{id}/like")
  public LikeService.LikeState like(
      @Context SecurityContext security, @PathParam("postId") UUID post, @PathParam("id") UUID id)
      throws SQLException {
    return comments.like(author(security), post, id, true);
  }

  @DELETE
  @Path("/{id}/like")
  public LikeService.LikeState unlike(
      @Context SecurityContext security, @PathParam("postId") UUID post, @PathParam("id") UUID id)
      throws SQLException {
    return comments.like(author(security), post, id, false);
  }

  private static UUID uuid(JsonNode body, String field, boolean required) {
    JsonNode value = body == null || !body.isObject() ? null : body.get(field);
    if (value == null || value.isNull()) {
      if (required) {
        throw EngagementErrors.invalid(field, "A valid id is required.");
      }
      return null;
    }
    try {
      return UUID.fromString(value.asText());
    } catch (IllegalArgumentException invalid) {
      throw EngagementErrors.invalid(field, "A valid id is required.");
    }
  }
}
