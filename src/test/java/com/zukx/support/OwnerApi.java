package com.zukx.support;

import io.agroal.api.AgroalDataSource;
import java.net.URI;
import java.net.http.HttpRequest;
import java.sql.SQLException;
import java.util.UUID;

public final class OwnerApi {
  private OwnerApi() {}

  public static UUID author(AgroalDataSource database) throws SQLException {
    UUID author = UUID.randomUUID();
    try (var connection = database.getConnection();
        var statement =
            connection.prepareStatement(
                """
            INSERT INTO authors (id, email, google_subject, handle, first_name, referral_source,
                                 setup_step, sample_completed)
            VALUES (?, ?, ?, ?, 'Fixture', 'Test', 5, true)
            """)) {
      statement.setObject(1, author);
      statement.setString(2, author + "@example.test");
      statement.setString(3, "fixture-" + author);
      statement.setString(4, "author-" + author.toString().substring(0, 18));
      statement.executeUpdate();
    }
    return author;
  }

  public static HttpRequest.Builder request(URI base, String key, UUID author, String path)
      throws Exception {
    return HttpRequest.newBuilder(base.resolve("/api/v1/me" + path))
        .header(
            "Authorization",
            "Bearer "
                + AuthorPublishingFixtures.serviceAssertion(
                    key, "zukx-backend", author.toString()));
  }
}
