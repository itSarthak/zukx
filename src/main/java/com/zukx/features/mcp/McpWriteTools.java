package com.zukx.features.mcp;

import com.zukx.features.mcp.McpRateLimiter.Kind;
import com.zukx.features.mcp.ToolChoices.Alignment;
import com.zukx.features.mcp.ToolChoices.Position;
import com.zukx.features.mcp.ToolChoices.Theme;
import com.zukx.features.mcp.ToolChoices.Width;
import com.zukx.features.mcp.auth.McpCaller;
import com.zukx.features.mcp.auth.Scope;
import com.zukx.features.mcp.markdown.BlockMarkdown;
import io.quarkiverse.mcp.server.Tool;
import io.quarkiverse.mcp.server.Tool.Annotations;
import io.quarkiverse.mcp.server.ToolArg;
import jakarta.inject.Inject;
import java.util.List;
import java.util.UUID;

/**
 * The tools that change a draft. Each needs {@code posts:write} and the revision the agent read,
 * and none accepts an author or account id. Nothing here publishes: readers see no change until the
 * author publishes.
 */
public class McpWriteTools {
  private static final String POST = "The id of a post, from list_posts or create_draft";
  private static final String REVISION =
      "The post's revision from get_post or from your last write; the change is refused if the post"
          + " has changed since";
  private static final String AFTER = "Put it after this block; give this or position, not both";
  private static final String WHERE = "Put it at the start or end; give this or after_block_id";
  private static final String INLINE =
      "The block's words in inline Markdown, as get_post shows them: **bold**, *italic*, ~~struck~~,"
          + " `code`, [label](https://...), <u>, <small>, <span data-size=\"large\">. A newline is a"
          + " line break. For a code block it is the raw code, with no ``` fences. Text types only.";
  private static final String ALIGNMENT = "Text types only";
  private static final String DROP_CAP = "A large first letter; only for type text";
  private static final String URL = "url-embed only: an http or https address";
  private static final String HTML =
      "html-embed only: HTML and CSS. Scripts never run from here; changing the HTML of a block whose"
          + " author turned scripts on turns them off";
  private static final String HEIGHT = "html-embed only: height in pixels, 80 to 1200";
  private static final String ASSET =
      "image only: an assetId from create_image_upload or add_image_from_url; empty removes the image";
  private static final String ALT =
      "image only: what the image shows; required with an image unless decorative";
  private static final String DECORATIVE = "image only: true if the image is only decoration";
  private static final String TABLE =
      "table only: one pipe table, header row, |---| row, then rows. Cells are plain text; <br> is a"
          + " line break";

  @Inject McpToolCalls calls;
  @Inject McpDraftEditor editor;

  @Tool(
      name = "create_draft",
      description =
          "Creates a new private draft, optionally with a title and content. Readers see nothing"
              + " until the author publishes. Give a new client_request_id (any unique text) for each"
              + " new draft and reuse it only to retry: a retry returns the same post, with"
              + " created=false, and changes nothing. markdown is split into blocks as described in"
              + " insert_blocks. At most 20 new drafts an hour.",
      annotations =
          @Annotations(
              readOnlyHint = false,
              destructiveHint = false,
              idempotentHint = true,
              openWorldHint = false))
  McpDraftEditor.Created createDraft(
      @ToolArg(
              name = "client_request_id",
              description = "A unique id you choose for this draft, such as a UUID")
          String clientRequestId,
      @ToolArg(description = "Up to 180 characters", required = false) String title,
      @ToolArg(description = "The article body as Markdown", required = false) String markdown) {
    return write(
        "create_draft",
        caller -> editor.create(caller.account(), clientRequestId, title, markdown));
  }

  @Tool(
      name = "insert_blocks",
      description =
          "Adds Markdown to a post as one or more blocks, in order. A paragraph is a text block; #"
              + " is a heading and ## a subheading (there are no deeper levels); > lines are a block"
              + " quote; each - or 1. line is one list item (no nesting; numbered lists start at 1);"
              + " ``` fences are a code block (the language is not stored); --- is a divider; a pipe"
              + " table is a table; ![alt](asset:<id>) on its own line is an image. Separate blocks"
              + " with blank lines. Raw HTML stays visible text. For subtitle, kicker, pull-quote,"
              + " private-note, tk-reminder, embeds, alignment or a drop cap use insert_block. Give"
              + " exactly one of after_block_id or position.",
      annotations =
          @Annotations(
              readOnlyHint = false,
              destructiveHint = false,
              idempotentHint = false,
              openWorldHint = false))
  McpDraftEditor.Written insertBlocks(
      @ToolArg(name = "post_id", description = POST) String postId,
      @ToolArg(description = REVISION) long revision,
      @ToolArg(description = "One or more blocks of Markdown") String markdown,
      @ToolArg(name = "after_block_id", description = AFTER, required = false) String afterBlockId,
      @ToolArg(description = WHERE, required = false) Position position) {
    return write(
        "insert_blocks",
        caller -> {
          var blocks = BlockMarkdown.parse(markdown);
          if (blocks.isEmpty()) {
            throw new McpToolFailure("VALIDATION_FAILED", "markdown: there is nothing to insert.");
          }
          blocks.forEach(block -> block.put("id", UUID.randomUUID().toString()));
          return editor.insert(
              caller.account(),
              McpReadTools.id(postId),
              revision,
              new McpDraftEditor.Place(afterBlockId, position),
              blocks);
        });
  }

  @Tool(
      name = "insert_block",
      description =
          "Adds one block of any type. Each type takes only its own fields: text types take markdown"
              + " and alignment (text also drop_cap); image takes asset_id, alt, decorative;"
              + " url-embed takes url; html-embed takes html and height; table takes table_markdown;"
              + " divider takes none. private-note and tk-reminder are for the author only and readers"
              + " never see them. Give exactly one of after_block_id or position.",
      annotations =
          @Annotations(
              readOnlyHint = false,
              destructiveHint = false,
              idempotentHint = false,
              openWorldHint = false))
  McpDraftEditor.Written insertBlock(
      @ToolArg(name = "post_id", description = POST) String postId,
      @ToolArg(description = REVISION) long revision,
      @ToolArg(description = "The kind of block") BlockType type,
      @ToolArg(name = "after_block_id", description = AFTER, required = false) String afterBlockId,
      @ToolArg(description = WHERE, required = false) Position position,
      @ToolArg(description = INLINE, required = false) String markdown,
      @ToolArg(description = ALIGNMENT, required = false) Alignment alignment,
      @ToolArg(name = "drop_cap", description = DROP_CAP, required = false) Boolean dropCap,
      @ToolArg(description = URL, required = false) String url,
      @ToolArg(description = HTML, required = false) String html,
      @ToolArg(description = HEIGHT, required = false) Integer height,
      @ToolArg(name = "asset_id", description = ASSET, required = false) String assetId,
      @ToolArg(description = ALT, required = false) String alt,
      @ToolArg(description = DECORATIVE, required = false) Boolean decorative,
      @ToolArg(name = "table_markdown", description = TABLE, required = false)
          String tableMarkdown) {
    var fields =
        new AgentBlocks.Fields(
            markdown,
            alignment,
            dropCap,
            url,
            html,
            height,
            assetId,
            alt,
            decorative,
            tableMarkdown);
    return write(
        "insert_block",
        caller -> {
          var block = AgentBlocks.create(type, UUID.randomUUID().toString(), fields);
          return editor.insert(
              caller.account(),
              McpReadTools.id(postId),
              revision,
              new McpDraftEditor.Place(afterBlockId, position),
              List.of(block));
        });
  }

  @Tool(
      name = "update_block",
      description =
          "Changes one block. Only the fields you give change; everything else in the block and the"
              + " post stays as it is. markdown replaces the block's words; sending back exactly what"
              + " get_post showed keeps the stored formatting. type converts between text types"
              + " (text, heading, subheading, subtitle, kicker, block-quote, pull-quote,"
              + " bulleted-list, numbered-list, code, private-note, tk-reminder).",
      annotations =
          @Annotations(
              readOnlyHint = false,
              destructiveHint = true,
              idempotentHint = false,
              openWorldHint = false))
  McpDraftEditor.Written updateBlock(
      @ToolArg(name = "post_id", description = POST) String postId,
      @ToolArg(description = REVISION) long revision,
      @ToolArg(name = "block_id", description = "The block's id, from get_post") String blockId,
      @ToolArg(description = "A new text type for the block", required = false) BlockType type,
      @ToolArg(description = INLINE, required = false) String markdown,
      @ToolArg(description = ALIGNMENT, required = false) Alignment alignment,
      @ToolArg(name = "drop_cap", description = DROP_CAP, required = false) Boolean dropCap,
      @ToolArg(description = URL, required = false) String url,
      @ToolArg(description = HTML, required = false) String html,
      @ToolArg(description = HEIGHT, required = false) Integer height,
      @ToolArg(name = "asset_id", description = ASSET, required = false) String assetId,
      @ToolArg(description = ALT, required = false) String alt,
      @ToolArg(description = DECORATIVE, required = false) Boolean decorative,
      @ToolArg(name = "table_markdown", description = TABLE, required = false)
          String tableMarkdown) {
    var fields =
        new AgentBlocks.Fields(
            markdown,
            alignment,
            dropCap,
            url,
            html,
            height,
            assetId,
            alt,
            decorative,
            tableMarkdown);
    return write(
        "update_block",
        caller ->
            editor.update(
                caller.account(), McpReadTools.id(postId), revision, blockId, type, fields));
  }

  @Tool(
      name = "move_block",
      description =
          "Moves one block without changing it. Give exactly one of after_block_id or position.",
      annotations =
          @Annotations(
              readOnlyHint = false,
              destructiveHint = false,
              idempotentHint = false,
              openWorldHint = false))
  McpDraftEditor.Written moveBlock(
      @ToolArg(name = "post_id", description = POST) String postId,
      @ToolArg(description = REVISION) long revision,
      @ToolArg(name = "block_id", description = "The block to move") String blockId,
      @ToolArg(name = "after_block_id", description = AFTER, required = false) String afterBlockId,
      @ToolArg(description = WHERE, required = false) Position position) {
    return write(
        "move_block",
        caller ->
            editor.move(
                caller.account(),
                McpReadTools.id(postId),
                revision,
                blockId,
                new McpDraftEditor.Place(afterBlockId, position)));
  }

  @Tool(
      name = "delete_block",
      description =
          "Removes one block from the draft. The last remaining block cannot be removed. There is no"
              + " undo through this server, so delete only what the author asked to remove.",
      annotations =
          @Annotations(
              readOnlyHint = false,
              destructiveHint = true,
              idempotentHint = false,
              openWorldHint = false))
  McpDraftEditor.Written deleteBlock(
      @ToolArg(name = "post_id", description = POST) String postId,
      @ToolArg(description = REVISION) long revision,
      @ToolArg(name = "block_id", description = "The block to remove") String blockId) {
    return write(
        "delete_block",
        caller -> editor.delete(caller.account(), McpReadTools.id(postId), revision, blockId));
  }

  @Tool(
      name = "update_post_settings",
      description =
          "Changes a post's settings, never its blocks. Only the settings you give change; an empty"
              + " string clears canonical_url or cover_asset_id and an empty list clears the tags."
              + " Changing the title of a published post does not change its address.",
      annotations =
          @Annotations(
              readOnlyHint = false,
              destructiveHint = true,
              idempotentHint = false,
              openWorldHint = false))
  McpDraftEditor.Written updatePostSettings(
      @ToolArg(name = "post_id", description = POST) String postId,
      @ToolArg(description = REVISION) long revision,
      @ToolArg(description = "Up to 180 characters", required = false) String title,
      @ToolArg(description = "Up to 5000 characters", required = false) String description,
      @ToolArg(description = "Up to 5 tags of up to 80 characters; replaces all", required = false)
          List<String> tags,
      @ToolArg(
              name = "canonical_url",
              description = "The https address of the original, if published elsewhere",
              required = false)
          String canonicalUrl,
      @ToolArg(description = "The reader colour theme", required = false) Theme theme,
      @ToolArg(description = "The article's width", required = false) Width width,
      @ToolArg(
              name = "cover_asset_id",
              description =
                  "An assetId from create_image_upload or add_image_from_url to use as the cover",
              required = false)
          String coverAssetId) {
    var settings =
        new McpDraftEditor.Settings(
            title, description, tags, canonicalUrl, theme, width, coverAssetId);
    return write(
        "update_post_settings",
        caller -> editor.settings(caller.account(), McpReadTools.id(postId), revision, settings));
  }

  /** Every writing tool needs the permission, the edit limit and a finished account. */
  private <T> T write(String tool, McpToolCalls.Action<T> action) {
    return calls.run(
        tool,
        Scope.POSTS_WRITE,
        Kind.EDIT,
        (McpCaller caller) -> {
          calls.requireSetup(caller.account());
          return action.run(caller);
        });
  }
}
