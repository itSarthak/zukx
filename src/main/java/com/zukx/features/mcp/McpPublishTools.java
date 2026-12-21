package com.zukx.features.mcp;

import com.zukx.features.mcp.McpRateLimiter.Kind;
import com.zukx.features.mcp.auth.Scope;
import com.zukx.features.onboarding.OnboardingService;
import com.zukx.features.posts.FeaturedPostService;
import com.zukx.features.posts.PostLifecycleService;
import com.zukx.features.posts.PostService;
import com.zukx.features.publishing.PublicationService;
import com.zukx.features.publishing.ReaderProjection;
import com.zukx.shared.http.ApiErrorMapper;
import io.agroal.api.AgroalDataSource;
import io.quarkiverse.mcp.server.Tool;
import io.quarkiverse.mcp.server.Tool.Annotations;
import io.quarkiverse.mcp.server.ToolArg;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The tools that change what readers see, and the check to run before them. Changing anything needs
 * {@code posts:publish} and the revision the agent read; none accepts an author or account id. The
 * address of an article is chosen at its first publication and never changes here.
 */
public class McpPublishTools {
  private static final String POST = "The id of a post, from list_posts";
  private static final String REVISION =
      "The post's revision from check_publish, get_post or your last change; the call is refused if"
          + " the post has changed since";
  private static final String SLUG_RULE = "[a-z0-9]+(-[a-z0-9]+)*";
  private static final int MAX_SLUG = 120;

  @Inject McpToolCalls calls;
  @Inject McpRateLimiter limiter;
  @Inject OnboardingService onboarding;
  @Inject PublicationService publications;
  @Inject PostLifecycleService lifecycle;
  @Inject FeaturedPostService featured;
  @Inject AgroalDataSource database;

  @Tool(
      name = "check_publish",
      description =
          "What publish_post would do for a post, without changing anything: the problems that block"
              + " publishing, the title and description readers would see, the address (slug and"
              + " publicUrl), whether this is the first publication, and who will be able to read"
              + " it. When firstPublish is false the address is fixed. Run it and show the author the"
              + " result before publish_post.",
      annotations =
          @Annotations(
              readOnlyHint = true,
              destructiveHint = false,
              idempotentHint = true,
              openWorldHint = false))
  Check checkPublish(@ToolArg(name = "post_id", description = POST) String postId) {
    return calls.run(
        "check_publish",
        Scope.POSTS_READ,
        Kind.READ,
        caller -> {
          calls.requireSetup(caller.account());
          var post = McpReadTools.id(postId);
          var detail = publications.postDetail(caller.account(), post);
          var draft = detail.draft();
          var projection = ReaderProjection.from(draft);
          var problems =
              new ArrayList<>(
                  PublicationService.problems(projection).entrySet().stream()
                      .map(problem -> problem.getKey() + ": " + problem.getValue())
                      .sorted()
                      .toList());
          if ("archived".equals(draft.status())) {
            problems.add("status: This post is archived. The author can restore it in ZUKX.");
          }
          String slug = publications.suggest(caller.account(), post, draft.title());
          var author = onboarding.profile(caller.account());
          boolean isPublic = "public".equals(author.visibility());
          return new Check(
              post,
              draft.revision(),
              draft.status(),
              problems.isEmpty(),
              problems,
              draft.slug() == null,
              detail.publication() != null && detail.pendingReaderChanges(),
              projection.title(),
              projection.description(),
              slug,
              isPublic ? publications.articleUrl(author.handle(), slug) : null,
              author.visibility(),
              isPublic
                  ? "Anyone: the account is public, so the article is listed on the author's wall"
                      + " and can be read at publicUrl."
                  : "Only the author: the account is private, so readers see a private-account"
                      + " notice instead of the article until the author makes the account public.");
        });
  }

  @Tool(
      name = "publish_post",
      description =
          "Makes the article public: publishes exactly the revision you name, either for the first"
              + " time or to replace the live version with the draft's unpublished changes. Before"
              + " calling it, run check_publish, show the author its result and get their"
              + " confirmation. slug sets the address at the first publication only; afterwards the"
              + " address cannot be changed. This server cannot archive or delete posts. At most 10"
              + " publications an hour.",
      annotations =
          @Annotations(
              readOnlyHint = false,
              destructiveHint = true,
              idempotentHint = false,
              openWorldHint = true))
  Published publishPost(
      @ToolArg(name = "post_id", description = POST) String postId,
      @ToolArg(description = REVISION) long revision,
      @ToolArg(
              description =
                  "First publication only: the address, in lowercase letters, numbers and single"
                      + " hyphens. Leave out to make one from the title",
              required = false)
          String slug) {
    return change(
        "publish_post",
        postId,
        revision,
        (account, draft) -> {
          if ("archived".equals(draft.status())) {
            throw new McpToolFailure(
                "CONFLICT", "This post is archived. The author can restore it in ZUKX.");
          }
          boolean first = draft.slug() == null;
          String requested = slug == null || slug.isBlank() ? null : slug;
          if (requested != null) {
            if (!first && !requested.equals(draft.slug())) {
              throw new McpToolFailure(
                  "URL_FIXED",
                  "The URL of a published article cannot be changed through the agent");
            }
            if (requested.length() > MAX_SLUG || !requested.matches(SLUG_RULE)) {
              throw new McpToolFailure(
                  "VALIDATION_FAILED",
                  "slug: use lowercase letters, numbers and single hyphens, at most 120"
                      + " characters.");
            }
          }
          var problems = PublicationService.problems(ReaderProjection.from(draft));
          if (!problems.isEmpty()) {
            throw new ApiErrorMapper.ValidationException(problems);
          }
          // Counted only now, so a refusal above does not use up the hour.
          limiter.check(account, Kind.PUBLISH);
          var live = publish(account, draft.id(), revision, requested, first);
          return new Published(
              draft.id(),
              live.revision(),
              "published",
              live.slug(),
              live.publicUrl(),
              first,
              live.privateAccount() ? "private" : "public");
        });
  }

  @Tool(
      name = "unpublish_post",
      description =
          "Takes a published article offline and off the wall; it becomes a draft with the same"
              + " content, and publishing it again uses the same address. Ask the author before"
              + " calling it. This server cannot archive or delete posts.",
      annotations =
          @Annotations(
              readOnlyHint = false,
              destructiveHint = true,
              idempotentHint = false,
              openWorldHint = true))
  Unpublished unpublishPost(
      @ToolArg(name = "post_id", description = POST) String postId,
      @ToolArg(description = REVISION) long revision) {
    return change(
        "unpublish_post",
        postId,
        revision,
        (account, draft) -> {
          if (!"published".equals(draft.status())) {
            throw new McpToolFailure(
                "CONFLICT", "This post is not published, so there is nothing to unpublish.");
          }
          var after =
              lifecycle.apply(account, draft.id(), revision, PostLifecycleService.Action.UNPUBLISH);
          return new Unpublished(draft.id(), after.revision(), after.status(), after.slug(), null);
        });
  }

  @Tool(
      name = "feature_post",
      description =
          "Features a published article at position 1, 2 or 3 on the author's public wall, or"
              + " removes it from those places with position 0 or no position. The article itself"
              + " stays published. If another post holds the position the call is refused and names"
              + " it; ask the author before passing it as replace_post_id.",
      annotations =
          @Annotations(
              readOnlyHint = false,
              destructiveHint = true,
              idempotentHint = false,
              openWorldHint = true))
  Featured featurePost(
      @ToolArg(name = "post_id", description = POST) String postId,
      @ToolArg(description = REVISION) long revision,
      @ToolArg(description = "1, 2 or 3; 0 or left out removes it", required = false)
          Integer position,
      @ToolArg(
              name = "replace_post_id",
              description = "The post now in that position, to take it off the wall",
              required = false)
          String replacePostId) {
    return change(
        "feature_post",
        postId,
        revision,
        (account, draft) -> {
          Integer slot = position == null || position == 0 ? null : position;
          if (slot != null && (slot < 1 || slot > 3)) {
            throw new McpToolFailure(
                "VALIDATION_FAILED",
                "position: use 1, 2 or 3, or 0 to remove the post from the wall.");
          }
          UUID replace = replacement(replacePostId, slot);
          if (!"published".equals(draft.status())) {
            throw new McpToolFailure(
                "CONFLICT", "Only a published article can be featured. Publish it first.");
          }
          UUID occupant = slot == null ? null : occupant(account, slot);
          if (replace != null && !replace.equals(occupant)) {
            throw new McpToolFailure(
                "CONFLICT",
                "replace_post_id: that post does not hold this position. Call list_posts to see"
                    + " the wall.");
          }
          if (occupant != null && !occupant.equals(draft.id()) && replace == null) {
            throw new McpToolFailure(
                "CONFLICT",
                "Position %d already holds another post. Ask the author, then call again with"
                        .formatted(slot)
                    + " replace_post_id="
                    + occupant
                    + " to take it off the wall, or choose another position.");
          }
          var result = featured.setPosition(account, draft.id(), revision, slot, replace);
          var live = publications.get(account, draft.id());
          return new Featured(
              draft.id(),
              result.revision(),
              "published",
              live.publicUrl(),
              result.featuredPosition(),
              result.affected().stream()
                  .map(FeaturedPostService.PostState::id)
                  .filter(id -> !id.equals(draft.id()))
                  .findFirst()
                  .orElse(null));
        });
  }

  private interface Change<T> {
    T apply(UUID account, PostService.Draft draft) throws Exception;
  }

  /** The permission, limit, setup, ownership and revision checks every change shares. */
  private <T> T change(String tool, String postId, long revision, Change<T> change) {
    return calls.run(
        tool,
        Scope.POSTS_PUBLISH,
        Kind.EDIT,
        caller -> {
          calls.requireSetup(caller.account());
          var draft = publications.postDetail(caller.account(), McpReadTools.id(postId)).draft();
          // The service checks again under a lock; this answers before any other complaint.
          if (draft.revision() != revision) {
            throw new WebApplicationException(412);
          }
          return change.apply(caller.account(), draft);
        });
  }

  private PublicationService.Snapshot publish(
      UUID author, UUID post, long revision, String slug, boolean first)
      throws SQLException, IOException {
    try {
      return publications.publish(author, post, revision, slug);
    } catch (WebApplicationException refused) {
      if (first && slug != null && refused.getResponse().getStatus() == 409) {
        throw new McpToolFailure(
            "CONFLICT",
            "slug: another of your posts already uses this address. Choose another, or leave slug"
                + " out to make one from the title.");
      }
      throw refused;
    }
  }

  private static UUID replacement(String replacePostId, Integer slot) {
    if (replacePostId == null || replacePostId.isBlank()) {
      return null;
    }
    if (slot == null) {
      throw new McpToolFailure(
          "VALIDATION_FAILED", "replace_post_id: give it only together with a position.");
    }
    try {
      return McpReadTools.id(replacePostId);
    } catch (McpToolFailure invalid) {
      throw new McpToolFailure(
          "VALIDATION_FAILED", "replace_post_id: use the id of the post now in that position.");
    }
  }

  private UUID occupant(UUID author, int position) throws SQLException {
    try (var connection = database.getConnection();
        var query =
            connection.prepareStatement(
                "SELECT id FROM posts WHERE author_id = ? AND featured_position = ?"
                    + " AND lifecycle_state_code = 1")) {
      query.setObject(1, author);
      query.setInt(2, position);
      try (var row = query.executeQuery()) {
        return row.next() ? row.getObject("id", UUID.class) : null;
      }
    }
  }

  record Check(
      UUID postId,
      long revision,
      String status,
      boolean canPublish,
      List<String> problems,
      boolean firstPublish,
      boolean hasUnpublishedChanges,
      String title,
      String description,
      String slug,
      String publicUrl,
      String accountVisibility,
      String readers) {}

  record Published(
      UUID postId,
      long revision,
      String status,
      String slug,
      String publicUrl,
      boolean firstPublish,
      String accountVisibility) {}

  record Unpublished(UUID postId, long revision, String status, String slug, String publicUrl) {}

  record Featured(
      UUID postId,
      long revision,
      String status,
      String publicUrl,
      Integer featuredPosition,
      UUID removedFromWall) {}
}
