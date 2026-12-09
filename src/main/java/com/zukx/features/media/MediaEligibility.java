package com.zukx.features.media;

import io.agroal.api.AgroalDataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import java.sql.SQLException;
import java.util.UUID;

@ApplicationScoped
public class MediaEligibility {
  @Inject AgroalDataSource database;

  AssetService.Asset requirePublic(UUID id) throws SQLException {
    try (var connection = database.getConnection();
        var statement =
            connection.prepareStatement(
                """
            SELECT a.storage_key, a.mime_type, a.size_bytes
            FROM assets a JOIN authors owner ON owner.id = a.owner_author_id
            WHERE a.id = ? AND owner.visibility_code = 1
              AND (
                -- A profile image is public for any non-private account, reader or author,
                -- because it appears beside their comments.
                a.id = owner.profile_image_asset_id
                OR (
                  owner.handle IS NOT NULL
                  AND (
                    a.id = owner.wall_cover_asset_id
                    OR EXISTS (
                      SELECT 1
                      FROM posts p
                      JOIN publications l ON p.id = l.post_id AND p.author_id = l.author_id
                      WHERE p.author_id = owner.id AND p.lifecycle_state_code = 1
                        AND p.slug IS NOT NULL AND p.first_published_at IS NOT NULL
                        AND (l.cover_asset_id = a.id OR EXISTS (
                          SELECT 1 FROM publication_assets pa
                          WHERE pa.post_id = l.post_id AND pa.author_id = l.author_id AND pa.asset_id = a.id
                        ))
                    )
                  )
                )
              )
            """)) {
      statement.setObject(1, id);
      try (var row = statement.executeQuery()) {
        if (!row.next()) {
          throw new WebApplicationException(404);
        }
        return new AssetService.Asset(row.getString(1), row.getString(2), row.getLong(3));
      }
    }
  }
}
