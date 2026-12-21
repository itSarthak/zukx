package com.zukx.features.mcp.images;

import com.zukx.features.media.AssetService;
import com.zukx.features.media.ImageUploads;
import com.zukx.shared.http.ApiErrorMapper.ValidationException;
import io.agroal.api.AgroalDataSource;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;
import org.jboss.resteasy.reactive.RestForm;
import org.jboss.resteasy.reactive.multipart.FileUpload;

/**
 * Where an agent sends a local image. The path is the credential: there is no sign-in, and the
 * image goes to the account that made the link, whatever the request says. It is outside {@code
 * /mcp}, so a personal access token is neither needed nor looked at.
 *
 * <p>The first request that reaches a link with a file of acceptable size spends it, whether or not
 * the image is then accepted.
 */
@Path("/api/v1/mcp-uploads/{secret}")
public class McpUploadResource {
  static final String PATH = "/api/v1/mcp-uploads/";
  private static final Logger LOG = Logger.getLogger(McpUploadResource.class.getName());

  @Inject UploadLinks links;
  @Inject ImageUploads uploads;
  @Inject AgroalDataSource database;

  public record Uploaded(UUID assetId, String mimeType, long size) {}

  @POST
  @Consumes(MediaType.MULTIPART_FORM_DATA)
  public Response form(@PathParam("secret") String secret, @RestForm("file") FileUpload file)
      throws IOException, SQLException {
    return accept(
        secret,
        file == null ? null : file.uploadedFile(),
        file == null ? null : file.contentType());
  }

  @POST
  @Consumes({"image/png", "image/jpeg", "image/gif", "image/svg+xml"})
  public Response raw(
      @PathParam("secret") String secret,
      File body,
      @HeaderParam("Content-Type") String contentType)
      throws IOException, SQLException {
    try {
      return accept(secret, body == null ? null : body.toPath(), mime(contentType));
    } finally {
      if (body != null) {
        Files.deleteIfExists(body.toPath());
      }
    }
  }

  private Response accept(String secret, java.nio.file.Path file, String mime)
      throws IOException, SQLException {
    long size = file == null ? 0 : Files.size(file);
    if (size > ImageUploads.MAX_BYTES) {
      throw new WebApplicationException(413);
    }
    var link = links.consume(secret).orElseThrow(NotFoundException::new);
    if (!stillActive(link)) {
      throw new NotFoundException();
    }
    String outcome = "refused";
    try {
      var stored = store(link.account(), file, size, mime);
      outcome = "ok";
      return Response.status(201)
          .type(MediaType.APPLICATION_JSON)
          .entity(new Uploaded(stored.id(), stored.mimeType(), stored.size()))
          .build();
    } finally {
      LOG.info(
          "operation=mcp_image_upload tokenId="
              + link.tokenId()
              + " accountId="
              + link.account()
              + " outcome="
              + outcome);
    }
  }

  private AssetService.Metadata store(UUID account, java.nio.file.Path file, long size, String mime)
      throws IOException, SQLException {
    if (file == null) {
      throw invalid("Send the image in a form field called file.");
    }
    try {
      return uploads.upload(account, file, size, mime);
    } catch (ValidationException quota) {
      throw quota;
    } catch (WebApplicationException refused) {
      if (refused.getResponse().getStatus() != 422) {
        throw refused;
      }
      throw invalid(
          "Use a PNG, JPEG, GIF or safe SVG image whose Content-Type matches its contents.");
    }
  }

  private static ValidationException invalid(String problem) {
    return new ValidationException(
        Map.of("file", problem + " Create a new upload link to try again."));
  }

  /** Revoking a token also cuts off the links it made. */
  private boolean stillActive(UploadLinks.Link link) throws SQLException {
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement(
                "SELECT 1 FROM access_tokens WHERE id = ? AND author_id = ?"
                    + " AND revoked_at IS NULL AND expires_at > now()")) {
      query.setObject(1, link.tokenId());
      query.setObject(2, link.account());
      try (var row = query.executeQuery()) {
        return row.next();
      }
    }
  }

  private static String mime(String contentType) {
    return contentType == null ? null : contentType.split(";", 2)[0].strip().toLowerCase();
  }
}
