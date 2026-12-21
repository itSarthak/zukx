package com.zukx.features.mcp.auth;

import static com.zukx.shared.security.OwnerIdentity.author;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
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
import java.util.List;
import java.util.UUID;

/**
 * Token management for the signed-in author. Like every {@code /api/v1/me} route it is reachable
 * only with the frontend's signed assertion, so a personal access token cannot manage tokens.
 */
@Path("/api/v1/me/access-tokens")
@Produces(MediaType.APPLICATION_JSON)
public class AccessTokenResource {
  @Inject AccessTokenService tokens;

  @GET
  public Items list(@Context SecurityContext security) throws SQLException {
    return new Items(tokens.list(author(security)));
  }

  @POST
  @Consumes(MediaType.APPLICATION_JSON)
  public Response create(@Context SecurityContext security, Create request) throws SQLException {
    if (request == null) {
      throw new WebApplicationException(422);
    }
    var issued =
        tokens.create(author(security), request.name(), request.expiresInDays(), request.scopes());
    return Response.status(201)
        .header("Cache-Control", "no-store")
        .entity(new Created(issued.summary(), issued.token()))
        .build();
  }

  @DELETE
  @Path("/{id}")
  public Response revoke(@Context SecurityContext security, @PathParam("id") UUID id)
      throws SQLException {
    tokens.revoke(author(security), id);
    return Response.noContent().build();
  }

  public record Create(String name, Integer expiresInDays, List<String> scopes) {}

  public record Items(List<AccessTokenService.Summary> items) {}

  public record Created(@JsonUnwrapped AccessTokenService.Summary summary, String token) {}
}
