# Local validation and PostgreSQL benchmarks

Recorded against the local Compose PostgreSQL 17.12 integration database (`127.0.0.1:15432`, `zukx_test`) after Flyway migrations `V1__author_publishing.sql` and `V2__monochrome_draft_default.sql`.

## Benchmark dataset shape and size

Generated and rolled back cleanly by `backend/scripts/benchmark-author-publishing.sql`:

- **Authors**: 6 authors (1 primary benchmark author + 5 background authors for multi-tenant index selectivity)
- **Posts / working drafts**: 2,000 total rows (1,000 for the primary author: 800 published, 150 unpublished drafts, 50 archived; 200 per background author)
- **Featured positions**: 3 slots occupied on the primary author's wall (`positions 1–3`)
- **Tags**: 10 tags with `publication_tags` links across all published rows (180–200 posts per tag across authors, 80 per tag for the primary author)
- **Assets**: 1 owned asset per author referenced by `working_drafts.thumbnail_asset_id`, `publications.cover_asset_id`, and `publication_assets`

## Representative query plans (`EXPLAIN (ANALYZE, BUFFERS)`)

All primary read paths execute via prepared statements (`PREPARE ... EXECUTE ...`) and use the intended schema indexes without full-table sequential scans on `posts` or `publications`:

| Access path | Plan highlights | Observed execution time | Buffers |
| --- | --- | --- | --- |
| Owner dashboard keyset page (50 of 1,000 posts) | `Index Scan using posts_dashboard on posts p` → `Nested Loop` → `Index Scan using working_drafts_pkey` → `Index Only Scan using publications_pkey` | 0.101 ms | 311 shared hits |
| Public wall unfiltered keyset page (20 of 800 live) | `Index Scan using posts_wall on posts p` → `Index Scan using publications_pkey on publications l` | 0.030 ms | 66 shared hits |
| Public wall tag-filtered keyset page (20 rows) | `Bitmap Index Scan on publication_tags_by_tag` → `Index Scan using posts_pkey` → `Index Scan using publications_pkey` | 0.281 ms | 802 shared hits |
| Public article lookup by author + slug claim | `Index Only Scan using post_slug_claims_author_id_slug_post_id_key` → `Index Scan using posts_author_id_id_key` → `Index Scan using publications_author_id_post_id_key` | 0.030 ms | 10 shared hits |

## Wall and tag read latency (100 iterations each)

Measured inside PostgreSQL via `clock_timestamp()` and `percentile_cont`:

- **Owner dashboard keyset page**: `p50 = 0.145 ms`, `p95 = 0.181 ms`
- **Public wall unfiltered keyset page**: `p50 = 0.123 ms`, `p95 = 0.144 ms`
- **Public wall tag-filtered keyset page**: `p50 = 0.141 ms`, `p95 = 0.455 ms`

## Concurrent draft-save contention (`pgbench`)

Measured with `pgbench` against a single post row locked with `SELECT ... FOR UPDATE` followed by `UPDATE working_drafts` and `UPDATE posts SET revision = revision + 1, updated_at = now()`:

- **Workload**: 8 concurrent clients, 4 threads, 3 seconds (`7,653` transactions)
- **Failed transactions**: `0` (`0.000%`)
- **Revision integrity**: started at `revision = 1`, ended at `revision = 7654` (`1 + 7653`, zero lost updates)
- **Throughput**: `2,547.33 tps`
- **Latency (including row lock waits)**: `avg = 3.138 ms`, `stddev = 2.908 ms`

## Verification matrix

- **Flyway migrations (`V1` + `V2`)**: Verified via `SchemaIT` and application startup against PostgreSQL 17.12.
- **OpenAPI contract coverage**: Verified via `OpenApiContractIT` against `/q/openapi?format=json` covering all internal auth, owner, reader, and media routes.
- **Frontend standalone & container build**: Verified `npm run build` (`output: "standalone"`) and `docker build -t zukx-frontend frontend`.
- **Backend package & container build**: Verified `./mvnw -B -DskipTests package` and `docker build -t zukx-backend backend`.
