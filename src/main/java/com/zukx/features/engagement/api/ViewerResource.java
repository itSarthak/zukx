package com.zukx.features.engagement.api;

import static com.zukx.shared.security.OwnerIdentity.author;

import com.zukx.features.engagement.service.AccountNames;
import com.zukx.features.engagement.service.AvatarTone;
import io.agroal.api.AgroalDataSource;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.SecurityContext;
import java.sql.SQLException;
import java.util.UUID;

@Path("/api/v1/me/viewer")
@Produces(MediaType.APPLICATION_JSON)
public class ViewerResource {
  @Inject AgroalDataSource database;

  /** Display name and avatar tone only. The email is never part of this response. */
  @GET
  public Viewer viewer(@Context SecurityContext security) throws SQLException {
    UUID account = author(security);
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement(
                "SELECT " + AccountNames.displayName("a") + " FROM authors a WHERE a.id = ?")) {
      query.setObject(1, account);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw EngagementErrors.notFound();
        }
        return new Viewer(rows.getString(1), AvatarTone.of(account));
      }
    }
  }

  public record Viewer(String displayName, int avatarTone) {}
}
