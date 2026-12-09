package com.zukx.features.reader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zukx.shared.http.CursorCodec;
import com.zukx.support.OwnerApi;
import io.agroal.api.AgroalDataSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.junit.jupiter.api.Test;

@QuarkusTest
class ReaderIT {
  @Inject AgroalDataSource database;
  @Inject ObjectMapper json;
  @Inject CursorCodec cursors;
  @TestHTTPResource URI base;

  @Test
  void readsOrderedLivePostsAndRechecksVisibility() throws Exception {
    UUID author = OwnerApi.author(database);
    UUID first = UUID.randomUUID();
    UUID second = UUID.randomUUID();
    update(
        """
        INSERT INTO posts (id, author_id, slug, featured_position, first_published_at)
        VALUES ('%s', '%s', 'first-post', 1, '2025-01-01T00:00:00Z'), ('%s', '%s', 'second-post', null, '2025-02-01T00:00:00Z');
        INSERT INTO post_slug_claims VALUES ('%s', 'first-post', '%s'), ('%s', 'old-post', '%s'),
            ('%s', 'second-post', '%s');
        INSERT INTO working_drafts (post_id, author_id, title) VALUES ('%s', '%s', 'Unpublished title'),
            ('%s', '%s', 'Later draft');
        INSERT INTO publications (post_id, author_id, source_revision, title, description, blocks, summary,
            reader_theme_code, wide, content_format_version)
        VALUES ('%s', '%s', 1, 'First', 'Description', '[{"id":"one","type":"text","text":"Reader body"}]',
            'Excerpt', 1, false, 1), ('%s', '%s', 1, 'Second', 'Another description',
            '[{"id":"two","type":"text","text":"Second body"}]', 'Second excerpt', 1, false, 1);
        """
            .formatted(
                first, author, second, author, author, first, author, first, author, second, first,
                author, second, author, first, author, second, author));
    String path = "/api/v1/reader/authors/author-" + author.toString().substring(0, 18);
    UUID tagId = UUID.randomUUID();
    String tag = "writing-" + tagId;
    update(
        """
        INSERT INTO tags VALUES ('%1$s', '%2$s', '%2$s');
        INSERT INTO publication_tags VALUES ('%3$s', '%1$s', 'Writing', 1);
        """
            .formatted(tagId, tag, second));

    try (var http = HttpClient.newHttpClient()) {
      var wall =
          http.send(HttpRequest.newBuilder(base.resolve(path)).build(), BodyHandlers.ofString());
      assertEquals(200, wall.statusCode());
      assertEquals("no-store", wall.headers().firstValue("Cache-Control").orElseThrow());
      var payload = json.readTree(wall.body());
      assertEquals("Second", payload.path("posts").get(0).path("title").asText());
      assertEquals("Excerpt", payload.path("posts").get(1).path("summary").asText());
      assertEquals(1, payload.path("featured").get(0).path("position").asInt());
      assertFalse(payload.path("posts").get(0).has("ownerPostId"));
      var tagged = json.readTree(get(http, path + "?tag=" + tag));
      assertEquals(1, tagged.path("posts").size());
      assertEquals("Second", tagged.path("posts").get(0).path("title").asText());
      assertEquals("First", tagged.path("featured").get(0).path("title").asText());
      assertEquals(tag, tagged.path("tags").get(0).path("slug").asText());
      var filtered = json.readTree(get(http, path + "?tag=unknown"));
      assertEquals(0, filtered.path("posts").size());
      assertEquals(1, filtered.path("featured").size());
      String cursor =
          cursors.encode(
              author,
              "",
              new CursorCodec.Position(OffsetDateTime.parse("2025-02-01T00:00:00Z"), second));
      var next = json.readTree(get(http, path + "?cursor=" + cursor));
      assertEquals(1, next.path("posts").size());
      var wrongFilter =
          http.send(
              HttpRequest.newBuilder(base.resolve(path + "?tag=unknown&cursor=" + cursor)).build(),
              BodyHandlers.discarding());
      assertEquals(422, wrongFilter.statusCode());
      var article = json.readTree(get(http, path + "/posts/first-post"));
      assertEquals("First", article.path("title").asText());
      assertEquals(
          first.toString(),
          article.path("postId").asText(),
          "The reader needs the post id to load engagement");
      assertEquals(
          "http://localhost:3000/@" + path.substring(path.lastIndexOf('/') + 1) + "/first-post",
          article.path("canonicalUrl").asText());
      assertEquals(
          "moved", json.readTree(get(http, path + "/posts/old-post")).path("state").asText());
      assertEquals(
          "missing", json.readTree(get(http, path + "/posts/missing")).path("state").asText());

      update("UPDATE authors SET visibility_code = 2 WHERE id = '" + author + "'");
      var privateResponse = json.readTree(get(http, path + "/posts/old-post"));
      assertEquals("private", privateResponse.path("state").asText());
      assertFalse(privateResponse.has("title"));
      assertEquals(2, privateResponse.size());
    }
  }

  private String get(HttpClient client, String path) throws Exception {
    return client
        .send(HttpRequest.newBuilder(base.resolve(path)).build(), BodyHandlers.ofString())
        .body();
  }

  private void update(String sql) throws SQLException {
    try (var connection = database.getConnection();
        var statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }
}
