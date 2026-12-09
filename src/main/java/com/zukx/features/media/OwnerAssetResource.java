package com.zukx.features.media;

import static com.zukx.shared.security.OwnerIdentity.author;

import com.zukx.features.engagement.service.EngagementRateLimiter;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;
import java.io.IOException;
import java.sql.SQLException;
import java.util.UUID;
import org.jboss.resteasy.reactive.RestForm;
import org.jboss.resteasy.reactive.multipart.FileUpload;

@Path("/api/v1/me/assets")
public class OwnerAssetResource {
  @Inject AssetService assets;
  @Inject UploadQuota quota;
  @Inject EngagementRateLimiter limiter;

  @POST
  @Consumes(MediaType.MULTIPART_FORM_DATA)
  public Response upload(@Context SecurityContext security, @RestForm("file") FileUpload file)
      throws IOException, SQLException {
    if (file == null) {
      throw new WebApplicationException(422);
    }
    UUID account = author(security);
    limiter.check(account, EngagementRateLimiter.Kind.UPLOAD);
    quota.require(account, file.size());
    try (var slot = quota.acquire()) {
      return Response.status(201)
          .type(MediaType.APPLICATION_JSON)
          .entity(assets.upload(account, file.uploadedFile(), file.contentType()))
          .build();
    }
  }

  @GET
  @Path("/{id}/content")
  public Response content(@Context SecurityContext security, @PathParam("id") UUID id)
      throws SQLException {
    return assets.response(assets.owned(author(security), id));
  }
}
