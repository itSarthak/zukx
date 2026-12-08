package com.zukx.features.reader;

import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.sql.SQLException;

@Path("/api/v1/reader/sitemap")
@Produces(MediaType.APPLICATION_JSON)
public class SitemapResource {
  @Inject ReaderQueries reader;

  @GET
  public Response sitemap() throws SQLException {
    return Response.ok(reader.sitemap()).build();
  }
}
