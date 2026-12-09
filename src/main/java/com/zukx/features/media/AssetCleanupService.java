package com.zukx.features.media;

import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.io.IOException;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@ApplicationScoped
public class AssetCleanupService {
  @Inject AgroalDataSource database;
  @Inject AssetService assets;

  /** Ids of uploads older than {@code uploadedBefore} that nothing refers to, oldest first. */
  public List<UUID> unusedBefore(OffsetDateTime uploadedBefore, int limit) throws SQLException {
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement(
                """
                SELECT a.id FROM assets a
                WHERE a.created_at < ?
                  AND NOT EXISTS (SELECT 1 FROM authors x WHERE a.id IN (x.profile_image_asset_id, x.wall_cover_asset_id))
                  AND NOT EXISTS (SELECT 1 FROM working_drafts d WHERE d.thumbnail_asset_id = a.id)
                  AND NOT EXISTS (SELECT 1 FROM draft_assets da WHERE da.asset_id = a.id)
                  AND NOT EXISTS (SELECT 1 FROM publications p WHERE p.cover_asset_id = a.id)
                  AND NOT EXISTS (SELECT 1 FROM publication_assets pa WHERE pa.asset_id = a.id)
                ORDER BY a.created_at LIMIT ?
                """)) {
      query.setObject(1, uploadedBefore);
      query.setInt(2, limit);
      var ids = new ArrayList<UUID>();
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          ids.add(rows.getObject(1, UUID.class));
        }
      }
      return ids;
    }
  }

  @Transactional(rollbackOn = Exception.class)
  public boolean reclaimIfUnused(UUID id, OffsetDateTime uploadedBefore)
      throws SQLException, IOException {
    try (var connection = database.getConnection();
        var lock =
            connection.prepareStatement(
                "SELECT id FROM assets WHERE id = ? AND created_at < ? FOR UPDATE")) {
      lock.setObject(1, id);
      lock.setObject(2, uploadedBefore);
      try (var row = lock.executeQuery()) {
        if (!row.next()) {
          return false;
        }
      }

      // Recheck after taking the asset lock, including references from private accounts.
      try (var delete =
          connection.prepareStatement(
              """
          DELETE FROM assets a
          WHERE a.id = ?
            AND NOT EXISTS (SELECT 1 FROM authors x WHERE a.id IN (x.profile_image_asset_id, x.wall_cover_asset_id))
            AND NOT EXISTS (SELECT 1 FROM working_drafts d WHERE d.thumbnail_asset_id = a.id)
            AND NOT EXISTS (SELECT 1 FROM draft_assets da WHERE da.asset_id = a.id)
            AND NOT EXISTS (SELECT 1 FROM publications p WHERE p.cover_asset_id = a.id)
            AND NOT EXISTS (SELECT 1 FROM publication_assets pa WHERE pa.asset_id = a.id)
          RETURNING storage_key
          """)) {
        delete.setObject(1, id);
        try (var row = delete.executeQuery()) {
          if (!row.next()) {
            return false;
          }
          assets.remove(row.getString("storage_key"));
          return true;
        }
      }
    }
  }
}
