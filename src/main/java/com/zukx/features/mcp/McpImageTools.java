package com.zukx.features.mcp;

import com.zukx.features.mcp.McpRateLimiter.Kind;
import com.zukx.features.mcp.auth.McpCaller;
import com.zukx.features.mcp.auth.Scope;
import com.zukx.features.mcp.images.UploadLinks;
import io.quarkiverse.mcp.server.Tool;
import io.quarkiverse.mcp.server.Tool.Annotations;
import jakarta.inject.Inject;
import java.time.Instant;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * The tools that add an image to the author's library. Both need {@code posts:write} and go through
 * the same checks as an upload from the editor.
 */
public class McpImageTools {
  @Inject McpToolCalls calls;
  @Inject UploadLinks links;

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

  record UploadLink(
      String uploadUrl, Instant expiresAt, String method, String field, String example) {}
}
