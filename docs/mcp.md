# MCP server for AI agents

The backend has an MCP server. An author connects Claude Code or Codex to their ZUKX account and drafts, edits and publishes articles from a conversation. The agent acts only as that author. No tool takes an author or account id.

The address is `https://zukx.onrender.com/mcp`. It speaks Streamable HTTP and serves both stateless clients (protocol 2026-07-28) and older stateful clients. The older SSE transport is not served. A request that names a browser `Origin` is refused unless that origin is listed in the settings.

## Access tokens

Every request needs a personal access token in `Authorization: Bearer zkx_pat_...`.

Create one in ZUKX under Settings, then AI agents (MCP). The token is shown once. Only its SHA-256 hash is stored. It lasts 30, 90 or 365 days. You can revoke it there at any time, and the next request with it fails. An account can have 10 active tokens.

| Scope           | Allows                                                          |
| --------------- | --------------------------------------------------------------- |
| `posts:read`    | Reading your profile and posts. Every token has it.             |
| `posts:write`   | Creating and editing drafts, post settings and images.          |
| `posts:publish` | Publishing, unpublishing and featuring. Off unless you tick it. |

A token works only on `/mcp`. It cannot create or list tokens, and it opens nothing under `/api/v1`.

## Tools

Arguments marked `?` are optional. Apart from `get_profile`, the tools need an account that has finished setup in the app.

| Tool                   | Scope           | Arguments | What it does |
| ---------------------- | --------------- | --------- | ------------ |
| `get_profile`          | `posts:read`    | none | Handle, name, setup state, visibility and the token's scopes. |
| `list_posts`           | `posts:read`    | `cursor?` | Your posts, 50 a page, most recently changed first. |
| `get_post`             | `posts:read`    | `post_id` | One post: settings, revision and each block as Markdown with its id. |
| `check_publish`        | `posts:read`    | `post_id` | What publishing would do, and what blocks it. Changes nothing. |
| `create_draft`         | `posts:write`   | `client_request_id`, `title?`, `markdown?` | A new private draft. A retry with the same id returns the same post. |
| `insert_blocks`        | `posts:write`   | `post_id`, `revision`, `markdown`, `after_block_id?`, `position?` | Adds Markdown as one or more blocks. |
| `insert_block`         | `posts:write`   | `post_id`, `revision`, `type`, `after_block_id?`, `position?`, `markdown?`, `alignment?`, `drop_cap?`, `url?`, `html?`, `height?`, `asset_id?`, `alt?`, `decorative?`, `table_markdown?` | Adds one block of any type. |
| `update_block`         | `posts:write`   | `post_id`, `revision`, `block_id`, `type?`, `markdown?`, `alignment?`, `drop_cap?`, `url?`, `html?`, `height?`, `asset_id?`, `alt?`, `decorative?`, `table_markdown?` | Changes only the fields given. |
| `move_block`           | `posts:write`   | `post_id`, `revision`, `block_id`, `after_block_id?`, `position?` | Moves one block. |
| `delete_block`         | `posts:write`   | `post_id`, `revision`, `block_id` | Removes one block. The last one stays. |
| `update_post_settings` | `posts:write`   | `post_id`, `revision`, `title?`, `description?`, `tags?`, `canonical_url?`, `theme?`, `width?`, `cover_asset_id?` | Changes settings, never blocks. |
| `create_image_upload`  | `posts:write`   | none | A one-time link for sending an image file. |
| `add_image_from_url`   | `posts:write`   | `url`, `post_id?`, `revision?`, `after_block_id?`, `position?`, `alt?`, `decorative?` | Downloads an image, and can insert it. |
| `publish_post`         | `posts:publish` | `post_id`, `revision`, `slug?` | Publishes exactly that revision. `slug` counts only the first time. |
| `unpublish_post`       | `posts:publish` | `post_id`, `revision` | Takes an article offline. It becomes a draft. |
| `feature_post`         | `posts:publish` | `post_id`, `revision`, `position?`, `replace_post_id?` | Puts an article in wall position 1, 2 or 3. 0 or none removes it. |

Where a tool takes `after_block_id` or `position` (`start` or `end`), give exactly one. `add_image_from_url` needs them only when it inserts.

Every change quotes the post's revision. If the post changed meanwhile, the change is refused and the agent reads it again. If you have unsaved edits in the editor when an agent saves, the editor shows its usual conflict notice.

The server asks the agent to show you `check_publish` and get your approval before publishing. It cannot check that the agent did. Leave `posts:publish` off if you want to publish yourself.

## What agents cannot do

- Archive, restore or delete a post.
- Change the address of an article that has been published.
- Change your profile or account settings, or manage tokens.
- Read or write comments, likes or notifications.
- Reach another author's posts.
- Turn scripts on in an HTML embed.

An agent may write the HTML and CSS of an embed. Only the author turns scripts on, for the code they saw. If an agent changes the HTML of a block that has scripts on, scripts are switched off.

Private notes and TK reminders can be read and written. Readers never see them.

## Limits

Limits are per account, across all its tokens.

| What | Limit | Setting | Default |
| ---- | ----- | ------- | ------- |
| Reading tools | a minute | `zukx.mcp.limit.reads` | 120 |
| Writing, image and publishing tools | a minute | `zukx.mcp.limit.edits` | 60 |
| New drafts | an hour | `zukx.mcp.limit.new-drafts` | 20 |
| Publications (`publish_post`) | an hour | `zukx.mcp.limit.publishes` | 10 |
| Requests of any kind | a minute | `zukx.mcp.limit.requests` | 300 |
| Sessions. One more closes the least recently used. | at once | `zukx.mcp.limit.sessions` | 10 |
| Open requests, event streams included | at once | `zukx.mcp.limit.open-requests` | 20 |
| Request body | each | `zukx.mcp.limit.body-size` | 2M |

The request and open-request limits answer `429` with `Retry-After`. A larger body gets `413`, and so does a handshake or subscription over 16 KB. A tool limit comes back as a tool error that says how long to wait. A post holds at most 400 blocks.

Images follow the rules of an upload from the editor: PNG, JPEG, GIF or a safe SVG, up to 8 MB and 24 million pixels. An account can upload 20 a minute and store 300 files and 500 MB.

- An upload link works once, for 10 minutes, and needs no token. An account can have 5 unused links. Revoking the token cuts off its links.
- `add_image_from_url` takes public `https` addresses only, with no user name or password. Private, loopback and link-local addresses are refused, also after a redirect. It follows 3 redirects, gives up after 30 seconds and runs 2 downloads at a time.

## Logging

Each tool call leaves one line with the token id, account id, tool and outcome. Token values and content are never logged.

```
operation=mcp_tool tool=get_post tokenId=... accountId=... outcome=ok
```

The outcome is `ok` or a reason such as `STALE_REVISION`, `MISSING_SCOPE` or `RATE_LIMITED`. A call refused before its tool runs, for an unknown tool or unusable arguments, has `outcome=REJECTED`. The tool name is `unknown` unless it is one of ours. An upload through a link logs `operation=mcp_image_upload` in the same way. Requests stopped by the request, size or open-request limits are not logged.

## Set up Claude Code

```sh
claude mcp add --transport http --scope user zukx https://zukx.onrender.com/mcp \
  --header "Authorization: Bearer zkx_pat_..."
claude mcp list
```

Inside Claude Code, `/mcp` shows the server and its tools.

## Set up Codex

Put the token in your shell profile (`~/.zshrc`), then open a new terminal.

```sh
export ZUKX_MCP_TOKEN=zkx_pat_...
```

Then add the server.

```sh
codex mcp add zukx --url https://zukx.onrender.com/mcp --bearer-token-env-var ZUKX_MCP_TOKEN
codex mcp list
```

Or add this to `~/.codex/config.toml`.

```toml
[mcp_servers.zukx]
url = "https://zukx.onrender.com/mcp"
bearer_token_env_var = "ZUKX_MCP_TOKEN"
```

## Test on your machine

1. Start Postgres and MinIO and the backend, as in the [README](../README.md). You need JDK 21 and a filled `.env`.

   ```sh
   docker compose up --build -d --wait postgres minio
   docker compose run --rm minio-init
   ./mvnw quarkus:dev
   ```

   The backend listens on port 8080. In dev it migrates the dev database at start, including `V10__access_tokens.sql`.

2. In the frontend, add this line to `.env.local` and restart its dev server. Settings then shows setup commands for your machine.

   ```
   NEXT_PUBLIC_ZUKX_MCP_URL=http://localhost:8080/mcp
   ```

3. Sign in, finish setup if asked, and create a token in Settings.

4. Add the local server under its own name. `--scope local` keeps it to the folder you run this in.

   ```sh
   claude mcp add --transport http --scope local zukx-local http://localhost:8080/mcp \
     --header "Authorization: Bearer zkx_pat_..."
   ```

To check the server without an agent, open a session with `curl` and list the tools.

```sh
export ZUKX_MCP_TOKEN=zkx_pat_...
MCP=http://localhost:8080/mcp
H=(-H "Authorization: Bearer $ZUKX_MCP_TOKEN"
   -H "Accept: application/json, text/event-stream"
   -H "Content-Type: application/json")

SESSION=$(curl -sS -D - -o /dev/null "$MCP" "${H[@]}" \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"curl","version":"1"}}}' \
  | tr -d '\r' | awk 'tolower($1)=="mcp-session-id:"{print $2}')
H+=(-H "Mcp-Session-Id: $SESSION" -H "Mcp-Protocol-Version: 2025-11-25")

curl -sS "$MCP" "${H[@]}" -d '{"jsonrpc":"2.0","method":"notifications/initialized"}'
curl -sS "$MCP" "${H[@]}" -d '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'
```

A `401` means the token is wrong, expired or revoked.

Image uploads work locally too. `create_image_upload` returns a link built from `ZUKX_MCP_PUBLIC_URL`, else `RENDER_EXTERNAL_URL`, else `http://localhost:8080`.

## Deployment

**Apply the migration first.** Production does not migrate at start. Apply `src/main/resources/db/migration/V10__access_tokens.sql` to the production database by hand before using tokens. Until then `/api/v1/me/access-tokens` and `/mcp` fail. Nothing else depends on it. Apply it the same way as earlier migrations, so that Flyway's history stays correct if you use it there.

| Variable                   | Setting                    | Value |
| -------------------------- | -------------------------- | ----- |
| `ZUKX_MCP_PUBLIC_URL`      | `zukx.mcp.public-url`      | Set it on Render to `https://zukx.onrender.com`. Upload links start with it. Do not rely on `RENDER_EXTERNAL_URL`. |
| `ZUKX_MCP_ALLOWED_ORIGINS` | `zukx.mcp.allowed-origins` | Browser origins allowed to call the server, comma separated. Leave empty: agents send no `Origin`. |
| `ZUKX_APP_ORIGIN`          | `zukx.public.origin`       | Already set. Article links that agents see start with it. |

The limits above can be changed with the matching variables, for example `ZUKX_MCP_LIMIT_READS`.

Render's free tier sleeps when idle. The first call after a pause can be slow or time out, so try again. Sessions, limit counters and unused upload links live in memory and are lost on restart. Clients carry on with their token.
