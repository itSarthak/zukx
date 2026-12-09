package com.zukx.features.engagement.api;

import static com.zukx.shared.security.OwnerIdentity.author;

import com.fasterxml.jackson.databind.JsonNode;
import com.zukx.features.engagement.service.NotificationService;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.SecurityContext;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;

@Path("/api/v1/me/notifications")
@Produces(MediaType.APPLICATION_JSON)
public class NotificationsResource {
  @Inject NotificationService notifications;

  @GET
  public NotificationService.Page list(
      @Context SecurityContext security,
      @QueryParam("unread") Boolean unread,
      @QueryParam("cursor") String cursor,
      @QueryParam("limit") Integer limit)
      throws SQLException {
    return notifications.list(author(security), Boolean.TRUE.equals(unread), cursor, limit);
  }

  @GET
  @Path("/unread-count")
  public Map<String, Long> unread(@Context SecurityContext security) throws SQLException {
    return Map.of("unread", notifications.unread(author(security)));
  }

  @PUT
  @Path("/{id}/read")
  public NotificationService.ReadResult read(
      @Context SecurityContext security, @PathParam("id") UUID id) throws SQLException {
    return notifications.read(author(security), id);
  }

  @POST
  @Path("/read-all")
  @Consumes(MediaType.APPLICATION_JSON)
  public NotificationService.MarkedAll readAll(@Context SecurityContext security, JsonNode body)
      throws SQLException {
    JsonNode through = body == null || !body.isObject() ? null : body.get("through");
    if (through == null || !through.isTextual()) {
      throw EngagementErrors.invalid("through", "Reload your notifications and try again.");
    }
    return notifications.readAll(author(security), through.asText());
  }
}
