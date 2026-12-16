package com.zukx.features.posts;

import com.zukx.features.readership.ReadershipCaches;
import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.WebApplicationException;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

@ApplicationScoped
public class PostLifecycleService {
  public enum Action {
    UNPUBLISH(1),
    ARCHIVE(2),
    RESTORE(1),
    DELETE(3);

    private final int state;

    Action(int state) {
      this.state = state;
    }
  }

  @Inject AgroalDataSource database;
  @Inject PostService posts;
  @Inject ReadershipCaches readership;

  @Transactional(rollbackOn = Exception.class)
  public PostService.Draft apply(UUID author, UUID post, long revision, Action action)
      throws SQLException, IOException {
    try (var connection = database.getConnection()) {
      int state = PostService.lockRevision(connection, author, post, revision);
      if ((action == Action.RESTORE && state != 2)
          || ((action == Action.ARCHIVE || action == Action.UNPUBLISH) && state != 1)) {
        throw new WebApplicationException(409);
      }
      int publications = remove(connection, post, "DELETE FROM publications WHERE post_id = ?");
      // The article stops accepting views and reads as soon as this commits.
      readership.invalidateGateAfterCommit(post);
      if (action == Action.UNPUBLISH && publications == 0) {
        throw new WebApplicationException(409);
      }
      boolean deleting = action == Action.DELETE;
      if (deleting) {
        remove(connection, post, "DELETE FROM working_drafts WHERE post_id = ?");
      }
      String clearIdentity = deleting ? ", slug = NULL, first_published_at = NULL" : "";
      try (var update =
          connection.prepareStatement(
              "UPDATE posts SET lifecycle_state_code = ?, featured_position = NULL,"
                  + " updated_at = now(), revision = revision + 1"
                  + clearIdentity
                  + " WHERE id = ?")) {
        update.setInt(1, action.state);
        update.setObject(2, post);
        update.executeUpdate();
      }
      return deleting ? null : posts.read(connection, author, post);
    }
  }

  private static int remove(Connection connection, UUID post, String sql) throws SQLException {
    try (var remove = connection.prepareStatement(sql)) {
      remove.setObject(1, post);
      return remove.executeUpdate();
    }
  }
}
