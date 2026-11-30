package com.zukx.features.media;

import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Response;
import java.sql.SQLException;
import java.util.UUID;

@Path("/api/v1/reader/media/{id}/content")
public class PublicMediaResource {
  @Inject MediaEligibility eligibility;
  @Inject AssetService assets;

  @GET
  public Response content(@PathParam("id") UUID id) throws SQLException {
    return assets.response(eligibility.requirePublic(id));
  }
}
