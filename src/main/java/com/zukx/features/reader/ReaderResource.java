package com.zukx.features.reader;

import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.sql.SQLException;

@Path("/api/v1/reader/authors/{handle}")
@Produces(MediaType.APPLICATION_JSON)
public class ReaderResource {
  @Inject ReaderQueries reader;

  @GET
  public Response wall(
      @PathParam("handle") String handle,
      @QueryParam("tag") String tag,
      @QueryParam("cursor") String cursor)
      throws SQLException {
    return response(reader.wall(handle, tag, cursor));
  }

  @GET
  @Path("/posts/{slug}")
  public Response article(@PathParam("handle") String handle, @PathParam("slug") String slug)
      throws SQLException, IOException {
    return response(reader.article(handle, slug));
  }

  private static Response response(ReaderQueries.Result data) {
    int status = data instanceof ReaderQueries.Missing ? 404 : 200;
    return Response.status(status).entity(data).header("Cache-Control", "no-store").build();
  }
}
