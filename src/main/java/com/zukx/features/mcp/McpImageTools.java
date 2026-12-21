package com.zukx.features.mcp;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zukx.features.mcp.McpRateLimiter.Kind;
import com.zukx.features.mcp.ToolChoices.Position;
import com.zukx.features.mcp.auth.McpCaller;
import com.zukx.features.mcp.auth.Scope;
import com.zukx.features.mcp.images.RemoteImages;
import com.zukx.features.mcp.images.UploadLinks;
import io.quarkiverse.mcp.server.Tool;
import io.quarkiverse.mcp.server.Tool.Annotations;
import io.quarkiverse.mcp.server.ToolArg;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * The tools that add an image to the author's library. Both need {@code posts:write} and go through
 * the same checks as an upload from the editor.
 */
public class McpImageTools {
  @Inject McpToolCalls calls;
  @Inject UploadLinks links;
  @Inject RemoteImages remote;
  @Inject McpDraftEditor editor;

  @ConfigProperty(name = "zukx.mcp.public-url")
  String publicUrl;

  @Tool(
      name = "create_image_upload",
      description =
          "Makes a one-time link for uploading an image file from your computer: PNG, JPEG, GIF or"
              + " SVG, up to 8 MB. The link works once, for 10 minutes, and needs no token. Upload"
              + " with your shell, using your file's path and the uploadUrl from the reply:"
              + " curl -sS -F 'file=@/path/to/image.png' '<uploadUrl>' . curl answers with JSON"
              + " holding assetId. Then show the image with insert_block (type image, asset_id, alt)"
              + " or make it the cover with update_post_settings (cover_asset_id). One attempt uses"
              + " the link up, even a refused one; make a new link to try again. For an image that"
              + " is already online use add_image_from_url instead.",
      annotations =
          @Annotations(
              readOnlyHint = false,
              destructiveHint = false,
              idempotentHint = false,
              openWorldHint = false))
  UploadLink createImageUpload() {
    return calls.run(
        "create_image_upload",
        Scope.POSTS_WRITE,
        Kind.EDIT,
        (McpCaller caller) -> {
          calls.requireSetup(caller.account());
          var issued = links.issue(caller.account(), caller.tokenId());
          String url = publicUrl.replaceAll("/+$", "") + "/api/v1/mcp-uploads/" + issued.secret();
          return new UploadLink(
              url,
              issued.expiresAt(),
              "POST",
              "file",
              "curl -sS -F 'file=@/path/to/image.png' '" + url + "'");
        });
  }

  @Tool(
      name = "add_image_from_url",
      description =
          "Downloads an image from a public https address into the author's library: PNG, JPEG, GIF"
              + " or SVG, up to 8 MB. Returns assetId, for insert_block (type image) or"
              + " update_post_settings (cover_asset_id). To also put it into a post in the same"
              + " call, give post_id, revision, alt (or decorative=true) and exactly one of"
              + " after_block_id or position. For a file on your computer use create_image_upload.",
      annotations =
          @Annotations(
              readOnlyHint = false,
              destructiveHint = false,
              idempotentHint = false,
              openWorldHint = true))
  Added addImageFromUrl(
      @ToolArg(description = "The image's own https address") String url,
      @ToolArg(name = "post_id", description = "To insert: the post", required = false)
          String postId,
      @ToolArg(description = "To insert: the post's current revision", required = false)
          Long revision,
      @ToolArg(
              name = "after_block_id",
              description = "To insert: after this block; give this or position",
              required = false)
          String afterBlockId,
      @ToolArg(description = "To insert: at the start or end", required = false) Position position,
      @ToolArg(description = "To insert: what the image shows", required = false) String alt,
      @ToolArg(description = "To insert: true if only decoration", required = false)
          Boolean decorative) {
    return calls.run(
        "add_image_from_url",
        Scope.POSTS_WRITE,
        Kind.EDIT,
        (McpCaller caller) -> {
          UUID account = caller.account();
          calls.requireSetup(account);
          if (postId == null) {
            if (revision != null
                || afterBlockId != null
                || position != null
                || alt != null
                || decorative != null) {
              throw new McpToolFailure(
                  "VALIDATION_FAILED",
                  "post_id: give it to insert the image, or leave out revision, after_block_id,"
                      + " position, alt and decorative.");
            }
            var stored = remote.add(account, url);
            return new Added(stored.id(), stored.mimeType(), stored.size(), null);
          }
          if (revision == null) {
            throw new McpToolFailure("VALIDATION_FAILED", "revision: required with post_id.");
          }
          UUID post = McpReadTools.id(postId);
          var place = new McpDraftEditor.Place(afterBlockId, position);
          // Everything that can be refused is refused before anything is downloaded or stored.
          image(UUID.randomUUID(), alt, decorative);
          editor.requireInsertable(account, post, revision, place);
          var stored = remote.add(account, url);
          try {
            var inserted =
                editor.insert(
                    account, post, revision, place, List.of(image(stored.id(), alt, decorative)));
            return new Added(stored.id(), stored.mimeType(), stored.size(), inserted);
          } catch (Exception failure) {
            throw new McpToolFailure(
                "NOT_INSERTED",
                "The image was saved with asset_id "
                    + stored.id()
                    + " but not inserted"
                    + (failure instanceof McpToolFailure refusal
                        ? ": " + refusal.getMessage() + "."
                        : ".")
                    + " Call get_post, then insert_block with that asset_id.");
          }
        });
  }

  private static ObjectNode image(UUID asset, String alt, Boolean decorative) {
    return AgentBlocks.create(
        BlockType.IMAGE,
        UUID.randomUUID().toString(),
        new AgentBlocks.Fields(
            null, null, null, null, null, null, asset.toString(), alt, decorative, null));
  }

  record Added(UUID assetId, String mimeType, long size, McpDraftEditor.Written inserted) {}

  record UploadLink(
      String uploadUrl, Instant expiresAt, String method, String field, String example) {}
}
