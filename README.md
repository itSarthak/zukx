# ZUKX backend

Use JDK 21, Docker Compose, and the Maven wrapper. Enable the tracked hook
with `git config core.hooksPath .githooks` and run
`./mvnw -B checkstyle:check spotless:check` for the same lint and format checks
as the hook. To format Java, use `./mvnw -B spotless:apply`.

See `.env.example` for the runtime settings. Add a random service signing
key to the ignored `.env` and use that same key in the frontend. Keep the
exact Google redirect URI registered for your frontend origin.

AI agents such as Claude Code and Codex connect to the MCP server at `/mcp`; see [docs/mcp.md](docs/mcp.md).

Start local infrastructure, initialize the private bucket, and run Quarkus:

```sh
docker compose up --build -d --wait postgres minio
docker compose run --rm minio-init
./mvnw quarkus:dev
```

Or let the helper do all of that, on JDK 21, and keep the ignored `.env` in step:

```sh
scripts/dev.sh               # Postgres + MinIO + Quarkus dev; the live signal is a no-op
scripts/dev.sh --realtime    # also local Supabase Realtime, and live signals really sent
scripts/dev.sh --noop        # back to the no-op signal
```

`--realtime` writes a marked block of local-only values into `.env` (safe to repeat) and applies the
private-channel policy. The frontend still needs the matching values from the section "Local
Supabase Realtime" below.

To turn the live signal on in Render, build the three variables from the values the notification
worker already uses and paste them in (Render, Environment, Edit as text):

```sh
scripts/render-env.sh                  # reads ../notification-worker/.env, copies to the clipboard
scripts/render-env.sh other.env        # or another file, for example your Koyeb values
SUPABASE_URL=https://<ref>.supabase.co SUPABASE_PUBLISHER_KEY=... scripts/render-env.sh
scripts/render-env.sh --boundary-secret --print   # also generate ZUKX_NOTIFICATION_BOUNDARY_SECRET
```

It refuses a local (`http://127.0.0.1`) URL, shows the key only in part, and reminds you to stop the
old worker afterwards.

Run the integration checks with isolated Compose services:

```sh
docker compose -p zukx-test --profile test up --build -d --wait postgres-test minio-test
docker compose -p zukx-test --profile test run --rm minio-test-init
./mvnw -B verify -Pintegration
docker compose -p zukx-test --profile test down
```

Run teardown separately if a preceding command fails. Use the linked root
technical README in the planning workspace for runtime settings and provider
provisioning. Keep deployment values in the environment, outside the image
build context. Build the service image with `docker build -t zukx-backend .`.

Compose builds the local MinIO image and bucket initializer from pinned MinIO
and `mc` source releases. The first build downloads and compiles the Go modules.
Development uses named volumes. The integration services use temporary storage
and start with empty data after teardown.
Development PostgreSQL listens on `127.0.0.1:25432`. Set
`ZUKX_DEV_POSTGRES_PORT` in both terminals if you need a different port.

Commit verified increments locally. Add the owner-supplied remote URL when
available and push only when requested. If hosted on GitHub, use standard
Linux CI runners within the owner's included allowance and set paid overage to
zero. Run the same checks locally when hosted capacity is unavailable.

See [local validation](docs/local-validation.md) and
`scripts/benchmark-author-publishing.sql` for PostgreSQL wall/tag query plans
and concurrent draft contention measurements against the Compose test database.

## Reader engagement settings

Reader engagement (likes, comments, bookmarks, notifications) adds these runtime
settings. Names only; keep values in the ignored `.env` and the host's secret store.

| Name                                                               | Used by          | Purpose                                                           |
| ------------------------------------------------------------------ | ---------------- | ----------------------------------------------------------------- |
| `ZUKX_SERVICE_SIGNING_SECRET`                                      | Quarkus, Next.js | Verifies the service assertion that carries the signed-in account |
| `ZUKX_NOTIFICATION_BOUNDARY_SECRET`                                | Quarkus          | Signs the "Mark all as read" boundary token (32+ characters)      |
| `ZUKX_REALTIME_BROADCASTER`                                        | Quarkus          | `off` (default, sends nothing), `noop` (accepts without sending; the `dev` default) or `supabase` |
| `SUPABASE_URL`                                                     | Quarkus          | Supabase project origin that carries the private live-inbox signal (https; plain http only for a local gateway) |
| `SUPABASE_PUBLISHER_KEY`                                           | Quarkus          | Server-held Supabase key used to publish `inbox_changed` and `activity_like` |
| `NEXT_PUBLIC_SUPABASE_URL`, `NEXT_PUBLIC_SUPABASE_PUBLISHABLE_KEY` | Browser          | Realtime subscription (publishable key only)                      |
| `ZUKX_SUPABASE_JWT_SECRET`                                         | Next.js          | Mints the 300 s realtime token for the signed-in account          |

### Live notification signal

The backend sends the live signal itself. When a comment or like commits, the new notification (and
the opt-in author like toast) is handed to an in-memory queue after the transaction commits; one
sender thread batches them into a single Supabase request, records the result on the
`notification_outbox` row, and retries failures in memory (2 s, 10 s, 45 s, jittered, then `failed`).
A circuit breaker pauses sending after three failed requests in a row. If the queue is full or the
process restarts, a recovery sweep sends what is still pending: once about 30 s after startup, and
again only after a failure. Rows older than 5 minutes are marked expired instead of sent (the browser
reloads on its own). There is no timer polling the database, so a serverless database can sleep.
Old finished outbox rows are deleted daily. The settings are under `zukx.realtime.*` in
`application.properties`.

The earlier Go worker (`notification-worker`, `worker` Compose profile and `scripts/worker-role.sql`)
is no longer needed.

To try it against the local Realtime from the section below:

```sh
ZUKX_REALTIME_BROADCASTER=supabase SUPABASE_URL=http://127.0.0.1:54321 \
  SUPABASE_PUBLISHER_KEY=<SERVICE_ROLE_KEY> ./mvnw quarkus:dev
```

### Upload limits and cleanup
`POST /api/v1/me/assets` allows 20 uploads a minute per account (`zukx.upload.limit.per-minute`, 429
with `Retry-After`), 300 files (`zukx.upload.max-assets`) and 500 MB (`zukx.upload.max-bytes`) per
account (422), and decodes at most 4 images at once per instance (`zukx.upload.concurrent-decodes`).
The totals come from the existing `assets` table. An hourly job inside the backend removes uploads
older than 48 hours (`zukx.assets.reclaim.min-age`) that no profile, draft or publication refers to;
set `zukx.assets.reclaim.enabled=false` to pause it.

### One-off tasks
**Default pictures for existing accounts.** Accounts created before sign-up assigned an
illustration may have no profile picture. `ZUKX_AVATAR_BACKFILL=dry` only logs how many; `=on`
gives each one a random bundled illustration (about 5 accounts a second, logging only counts, safe
to re-run, one instance at a time through a Postgres advisory lock). Run it once: deploy with `dry`,
read the log line, switch to `on`, wait for `Avatar backfill done`, then remove the variable (it is
off by default). Check with `SELECT count(*) FROM authors WHERE profile_image_asset_id IS NULL`.

### Engagement routes

All routes sit under `/api/v1`, answer `Cache-Control: no-store`, and take the
account only from the signed service assertion. No route accepts an account id.
Writes need a signed-in reader; reading an article's counts and comments works
for guests.

| Route                                                                | Purpose                                                                                         |
| -------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------- |
| `GET /posts/{postId}/engagement`                                     | Like and comment counts, plus the viewer's own like and bookmark flags                          |
| `PUT` / `DELETE /posts/{postId}/like`                                | Like or unlike (idempotent); a new like notifies the author once per liker; authors cannot like their own article (403)            |
| `GET /posts/{postId}/likes`                                          | Who liked the article, newest first; the article's author only (others get 404)                 |
| `GET /posts/{postId}/comments`                                       | Oldest-first keyset page of roots, or of one parent's replies with `parentId`                   |
| `POST /posts/{postId}/comments`                                      | Create a comment or reply; the client id makes retries safe (201 new, 200 replay, 409 conflict) |
| `DELETE /posts/{postId}/comments/{id}`                               | Soft-delete your own comment                                                                    |
| `GET /posts/{postId}/comments/{id}/context`                          | The path from the root to a comment, for deep links                                             |
| `PUT` / `DELETE /posts/{postId}/comments/{id}/like`                  | Like or unlike a comment; a new like notifies the comment's author once per liker               |
| `GET /me/notifications`, `GET /me/notifications/unread-count`        | Inbox page and badge count                                                                      |
| `POST /me/notifications/read-all`, `PUT /me/notifications/{id}/read` | Bounded mark-all-as-read and single read                                                        |
| `GET /me/bookmarks?filter=all\|available\|unavailable`               | Newest-saved-first page; counts come with the first page only                                   |
| `PUT` / `DELETE /me/bookmarks/{postId}`                              | Save (404 when the article is not public) or remove (always allowed)                            |

Writes are rate limited per account: 10 comments, 60 likes, and 60 bookmark
changes a minute. A limited call answers `429` with `Retry-After`.

### Running the tests

```sh
export JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-21.jdk/Contents/Home
./mvnw -B -q spotless:apply
./mvnw -B test        # unit and resource tests against the Compose test database
./mvnw -B verify      # adds the integration profile (needs the MinIO containers)
```

### Local Supabase Realtime (live badge and toasts)

`compose.yaml` has a `supabase` profile with just what the app uses: a Supabase Postgres, the
Realtime server, and a small gateway at `http://127.0.0.1:54321`. The secrets in it are fixed,
local-only values.

```sh
docker compose --profile supabase up -d                      # first start pulls about 2.3 GB
docker compose --profile supabase exec -T supabase-db psql -U supabase_admin -d postgres \
  -v ON_ERROR_STOP=1 < scripts/supabase-realtime-policy.sql   # once, after Realtime's first start
python3 scripts/supabase-local-keys.py                        # prints JWT_SECRET, ANON_KEY, SERVICE_ROLE_KEY
```

Put the printed values in these places (names only here):

| Where                      | Name                                   | Value                    |
| -------------------------- | -------------------------------------- | ------------------------ |
| `frontend/.env.local`      | `ZUKX_SUPABASE_JWT_SECRET`             | `JWT_SECRET`             |
| `frontend/.env.local`      | `NEXT_PUBLIC_SUPABASE_URL`             | `http://127.0.0.1:54321` |
| `frontend/.env.local`      | `NEXT_PUBLIC_SUPABASE_PUBLISHABLE_KEY` | `ANON_KEY`               |
| shell, when starting the backend | `SUPABASE_URL`                   | `http://127.0.0.1:54321` |
| shell, when starting the backend | `SUPABASE_PUBLISHER_KEY`         | `SERVICE_ROLE_KEY`       |
| shell, when starting the backend | `ZUKX_REALTIME_BROADCASTER`      | `supabase`               |

Restart the Next.js dev server afterwards, because `NEXT_PUBLIC_` values are read at start. Stop
Supabase with `docker compose --profile supabase down` (add `-v` to wipe its data).

### Default avatars

A reader's first Google sign-in gives them a random illustrated profile picture, so nobody starts
as a blank circle. It is picked from a fixed pool of 60 faces bundled in
`src/main/resources/avatars/` (30 DiceBear `lorelei`, 30 `adventurer`); nothing calls DiceBear when
someone signs in. Each account gets its own copy as a normal asset, so changing or removing it in
Settings works like any other profile image, and a later sign-in never puts it back.

- Only newly created accounts get one. Existing accounts are untouched.
- If storage is down, the sign-in still succeeds and the account simply has no picture (a warning is
  logged).
- `adventurer` is CC BY 4.0, so the product needs a visible credit for it. The wording is in
  `src/main/resources/avatars/ATTRIBUTION.md`; `lorelei` is CC0.
- `python3 scripts/avatar-pool/generate.py` rebuilds the pool if you want different faces.

### Demo data for local testing

`scripts/dev-seed/seed.py` fills the dev database with fictional writers and readers, 40 articles,
comments, likes, bookmarks, and notifications. Text lives in `scripts/dev-seed/content/`.

```sh
python3 scripts/dev-seed/seed.py seed --owner <your-handle>   # add (safe to re-run)
python3 scripts/dev-seed/seed.py live --count 6 --every 4      # new comments that arrive live
python3 scripts/dev-seed/seed.py clean                         # remove exactly what seed added
python3 scripts/dev-seed/seed.py avatars                       # (re)attach profile images (seed does this too)
```

Only rows the script created are touched. Real accounts and articles are never changed.
