package com.zukx.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.support.AuthorPublishingFixtures.Seed;
import io.agroal.api.AgroalDataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.sql.SQLException;
import java.util.UUID;

/** Test helper: seeds posts and readers and calls the engagement API the way the BFF does. */
public final class EngagementWorld {
  public final AgroalDataSource database;
  public final ObjectMapper json;
  public final URI base;
  public final String key;
  public final HttpClient http = HttpClient.newHttpClient();

  public EngagementWorld(AgroalDataSource database, ObjectMapper json, URI base, String key) {
    this.database = database;
    this.json = json;
    this.base = base;
    this.key = key;
  }

  public Seed post() throws SQLException {
    try (var connection = database.getConnection()) {
      connection.setAutoCommit(false);
      Seed seed = AuthorPublishingFixtures.seedPublishedPost(connection);
      connection.commit();
      return seed;
    }
  }

  public UUID reader() throws SQLException {
    return OwnerApi.author(database);
  }

  /** A reader with no handle, as real readers are, who has uploaded a profile image. */
  public UUID readerWithPhoto(UUID asset) throws SQLException {
    UUID reader = reader();
    try (var connection = database.getConnection();
        var statement = connection.createStatement()) {
      statement.executeUpdate("UPDATE authors SET handle = NULL WHERE id = '" + reader + "'");
      statement.executeUpdate(
          "INSERT INTO assets (id, owner_author_id, storage_key, mime_type, size_bytes) "
              + "VALUES ('%s', '%s', 'minio/%s', 'image/png', 1)".formatted(asset, reader, asset));
      statement.executeUpdate(
          "UPDATE authors SET profile_image_asset_id = '%s' WHERE id = '%s'"
              .formatted(asset, reader));
    }
    return reader;
  }

  public void setVisibility(UUID account, int code) throws SQLException {
    try (var connection = database.getConnection();
        var update =
            connection.prepareStatement("UPDATE authors SET visibility_code = ? WHERE id = ?")) {
      update.setInt(1, code);
      update.setObject(2, account);
      update.executeUpdate();
    }
  }

  public HttpResponse<String> call(UUID account, String method, String path, String body)
      throws Exception {
    return http.send(
        EngagementApi.send(base, key, account, method, path, body), BodyHandlers.ofString());
  }

  public HttpResponse<String> comment(UUID account, UUID post, UUID id, UUID parent, String body)
      throws Exception {
    return call(
        account, "POST", "/posts/" + post + "/comments", EngagementApi.comment(id, parent, body));
  }

  /** Creates a comment and returns its id, failing the test unless it was created. */
  public UUID say(UUID account, UUID post, UUID parent, String body) throws Exception {
    UUID id = UUID.randomUUID();
    var response = comment(account, post, id, parent, body);
    if (response.statusCode() != 201) {
      throw new AssertionError("Expected 201 but was " + response.statusCode() + response.body());
    }
    return id;
  }

  public JsonNode read(HttpResponse<String> response) throws Exception {
    return json.readTree(response.body());
  }

  public JsonNode list(UUID account, UUID post, String query) throws Exception {
    var response =
        call(account, "GET", "/posts/" + post + "/comments" + (query == null ? "" : query), null);
    if (response.statusCode() != 200) {
      throw new AssertionError("Expected 200 but was " + response.statusCode());
    }
    return read(response);
  }

  public long count(String sql, Object... inputs) throws SQLException {
    try (var connection = database.getConnection();
        var query = connection.prepareStatement(sql)) {
      for (int i = 0; i < inputs.length; i++) {
        query.setObject(i + 1, inputs[i]);
      }
      try (var rows = query.executeQuery()) {
        rows.next();
        return rows.getLong(1);
      }
    }
  }
}
