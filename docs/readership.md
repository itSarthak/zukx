# Unique views and reads

How ZUKX counts the people who open an article (**unique views**) and the people who actually
read it (**reads**). This page describes the data model, the rules the backend enforces, and the
HTTP APIs.

## Data model (PostgreSQL)

Four tables hold everything. They are added by `V7__readership.sql` and
`V8__visitor_aliases.sql`.

### `post_views`

One row per post and visitor. There is no date in the key, so "unique" means **lifetime distinct
visitors**: real reach, not daily reach.

| Column | Type | Notes |
| --- | --- | --- |
| `post_id` | uuid | Foreign key to `posts`. Part of the primary key. |
| `visitor_id` | varchar(40) | `u_<account uuid>` for a signed-in reader, `a_<cookie uuid>` for a guest. Part of the primary key. |
| `visitor_type` | varchar(4) | `user` or `anon`. |
| `first_viewed_at` | timestamptz | |
| `last_viewed_at` | timestamptz | |
| `view_count` | int | Total raw visits by this visitor. |

Primary key `(post_id, visitor_id)`. An extra index on `visitor_id` makes the sign-in merge fast.

### `post_engagement`

Reading behaviour, one row per post and visitor.

| Column | Type | Notes |
| --- | --- | --- |
| `post_id`, `visitor_id` | uuid, varchar(40) | Primary key, same shape as above. |
| `first_viewed_at`, `last_pinged_at` | timestamptz | `last_pinged_at` limits how fast time can accumulate. |
| `max_scroll_percent` | smallint | 0–100. Only ever rises. |
| `active_seconds` | int | Seconds the tab was visible. Only ever rises. |
| `is_read` | boolean | Flips once, never reverts. |
| `read_at` | timestamptz | Set when `is_read` flips. A check constraint keeps the two in step. |

### `post_stats`

Cached counters, so showing a number never counts rows.

| Column | Type |
| --- | --- |
| `post_id` | uuid, primary key, foreign key to `posts` |
| `unique_views` | bigint |
| `reads` | bigint |

The counters live in their own table, not on `posts`, so counting never locks the `posts` row that
publish, unpublish and archive use.

### `visitor_aliases`

The fallback for guests whose browser does not keep our cookie.

| Column | Type | Notes |
| --- | --- | --- |
| `fingerprint` | char(64) | Primary key. Lowercase hex, a salted hash (see below). |
| `visitor_id` | uuid | The anonymous id every cookie-less request from this fingerprint is counted under. |
| `created_at` | timestamptz | Rows older than 2 days are deleted as new ones are written. |

### The core write

A first visit inserts the row and raises the counter in one statement. A repeat visit only touches
the existing row.

```sql
WITH v AS (
  INSERT INTO post_views (post_id, visitor_id, visitor_type) VALUES ($1, $2, $3)
  ON CONFLICT (post_id, visitor_id)
  DO UPDATE SET last_viewed_at = now(), view_count = post_views.view_count + 1
  RETURNING (xmax = 0) AS inserted)          -- true only for a brand-new row
INSERT INTO post_stats (post_id, unique_views) SELECT $1, 1 FROM v WHERE inserted
ON CONFLICT (post_id) DO UPDATE SET unique_views = post_stats.unique_views + 1;
```

## Rules the backend enforces

- **Who is a visitor.** A signed-in reader is counted by account, so they count once across
  devices. A guest is counted by a random id in a first-party cookie.
- **What is a read.** Both of these must hold:
  - scroll depth is at least **75%**, and
  - active time is at least **half of the expected reading time**, where expected seconds are
    `word_count ÷ 220 × 60`.

  Either signal alone is easy to fake: an idle tab has time but no scrolling, and a skimmer
  scrolls to the end in a second. A read flips once and is never re-evaluated downward.
- **Active time cannot be inflated.** After a visitor's first ping, each ping adds at most the real
  time since the previous ping plus 2 seconds, and never more than 60 seconds. A visitor's first
  ping, which has nothing earlier to be measured against, is capped at 15 seconds.
- **Authors do not count.** An author opening their own article is neither a view nor a read.
- **Only the author sees reads.** Everyone else gets `null` for `reads`.
- **A guest who signs in is one person.** Their guest history moves to their account on their next
  request. If the account already had a row for the same post, the duplicate is removed and the
  cached counters are corrected.
- **Reading implies viewing.** A visitor's first buffered progress also registers their view if it
  is missing when it is written, so reads can never exceed views.
- **Rate limit.** 120 requests a minute per visitor (`zukx.readership.limit.per-minute`).

### Guests whose browser keeps no cookie

When a request arrives without our cookie, the Next.js server computes a **same-day fingerprint**:
an HMAC of the IP network and the User-Agent, keyed by a salt derived from the server's secret and
today's UTC date.

- The salt makes the hash unguessable (the IPv4 space is small enough to brute-force an unsalted
  hash) and changes every day, so a person cannot be linked across days.
- The raw IP is never stored or forwarded. IPv6 is reduced to its /64, because a device's privacy
  address changes daily inside it.
- The backend counts every cookie-less request from that fingerprint under the **first** anonymous
  id seen for it that day, so such a reader is one visitor, not a new one per request.
- It is a best-effort fallback. A reader whose IP changes mid-day looks like a new visitor, and the
  hash resets at midnight UTC.

## When the database is written

The database can be a serverless one that bills for the time it is awake, so readership avoids
touching it when it can.

- **A view** is written straight away, in one statement. The article page has already read the
  database at that moment, so this adds almost no awake time.
- **Reading progress is held in memory.** A ping updates the visitor's totals for the page session
  and answers at once. The session totals decide whether the article counts as read, so the page
  can stop pinging.
- **Buffered progress is written in bulk**, in a handful of statements for the whole batch, at the
  first of these:
  1. **Piggyback.** A view write that happens anyway carries the batch along, if the last flush was
     at least 2 minutes ago (`zukx.readership.flush.piggyback-after`).
  2. **Fallback.** One flush 30 minutes after the first buffered ping
     (`zukx.readership.flush.fallback`). It is armed by data arriving, never by polling.
  3. **Size.** 2,000 buffered visitors (`zukx.readership.buffer.flush-at`).
  4. **Shutdown.** The process writes the buffer before it stops.
  5. **Before a guest is merged into an account**, so a late write cannot bring the guest id back.
- **The database has the final say.** When a batch is written, `is_read` is decided again from the
  visitor's stored totals, which can only be larger than the session's, and the counters are raised
  by exactly the rows that were really added.
- **Short-lived caches** answer repeated questions without a query: whether an article is live and
  who wrote it (60 seconds; a "no" for 10), the counts shown to an author (30 seconds, nudged as
  views and reads arrive), the id a cookie-less browser is counted under, and an article's word
  count (10 minutes).

What this costs, in plain terms:

- Reads reach the database up to 30 minutes late when nothing else is happening, usually within 2
  minutes. An author's own numbers still move at once while their counts are cached.
- A crash or a hard kill loses the reading progress buffered since the last flush. A normal stop
  does not. Views and notifications are never buffered.
- An article that was just unpublished can still accept views for up to a minute.

## APIs

These are the browser-facing routes, served by the Next.js app on the same origin. The backend
equivalents live under `/api/v1/posts/{postId}/...` and accept only a short-lived signed service
token from the frontend server.

### `POST /api/posts/{postId}/view`

Records that the visitor opened the article. Repeat visits never add a unique view.

- **Body:** none.
- **Success:** `204 No Content`.
- **Errors:** `404` the article is not live and public; `429` rate limit exceeded (with
  `Retry-After`).

### `POST /api/posts/{postId}/read-progress`

Reports reading progress. To keep server load low the page sends **one ping after the first 10
seconds of reading, then one every 30 seconds** (every 60 once the page has been read for 5
minutes), plus a last one when the reader leaves or hides the tab. A reader who stays three minutes
sends about seven requests, and a tab left open for the full 30 minutes of active time sends under
40. As soon as the answer says `read: true`, the page stops sending.

```json
{ "scrollPercent": 80, "activeSeconds": 30 }
```

- `scrollPercent`: the deepest point reached so far, 0–100.
- `activeSeconds`: seconds of active time since the previous ping, 0–60.
- **Success:** `200 OK` with `{ "read": true }` once the article counts as read for this visitor,
  otherwise `{ "read": false }`.
- **Errors:** `404` not live; `422` a value is out of range; `429` rate limit exceeded.

### `GET /api/posts/{postId}/readership`

```json
{ "uniqueViews": 1248, "reads": 412 }
```

- `reads` is **`null`** unless the caller is the article's author.
- **Errors:** `404` not live.

### Common behaviour

- `postId` must be a UUID, otherwise the request is rejected with `404` before reaching the
  backend.
- Writes need a same-origin `Origin` header (`403` otherwise). Responses are `Cache-Control:
  no-store`.
- A signed-in reader is identified from their session. A guest is identified by the `zukx_vid`
  cookie: `HttpOnly`, `SameSite=Lax`, `Secure` on https, valid for one year. It is set on a guest's
  first request and cleared once a signed-in reader's guest history has been merged.
- No route accepts an account id from the client. Identity comes only from the signed service
  token.

### Public article payload

The public article response also carries `uniqueViews`, so the page can show "1.2K views" in its
meta line without a second request.

## Design choices

- **No Redis and no polling.** Views are single upserts, and progress is buffered in this process
  and flushed when the database is already awake. Nothing queries it on a timer.
- **Counters in their own table.** It keeps counting away from the row that publishing locks.
- **Lifetime key, not per-day.** A per-day table can be added later for trend charts. It should not
  replace the lifetime table.
- **Accepted blind spot.** A visitor who is signed out, clears cookies and has a rotating IP cannot
  be recognised. Every analytics system shares this limit. ZUKX does not try to defeat it with
  fingerprinting beyond the same-day fallback above.
- **Storage.** `post_views` measured about 294 bytes per row at 3 million rows (843 MB), because the
  visitor id is stored as text. Storing it as a `uuid` would cut that by roughly 45%.
