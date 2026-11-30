\pset pager off
\timing on

BEGIN;

DO $$
DECLARE
  v_primary uuid := '00000000-0000-4000-8000-000000000001';
  v_author uuid;
  v_post uuid;
  v_asset uuid;
  v_tag_ids uuid[] := ARRAY[]::uuid[];
  v_tag uuid;
  i int;
  a int;
  v_state smallint;
  v_pub_at timestamptz;
  v_slug text;
BEGIN
  FOR i IN 1..10 LOOP
    v_tag := ('00000000-0000-4000-9000-' || lpad(i::text, 12, '0'))::uuid;
    v_tag_ids := array_append(v_tag_ids, v_tag);
    INSERT INTO tags (id, normalized_name, slug)
    VALUES (v_tag, 'bench tag ' || i || ' ' || v_tag, 'bench-tag-' || i);
  END LOOP;

  FOR a IN 1..6 LOOP
    v_author := CASE WHEN a = 1 THEN v_primary ELSE gen_random_uuid() END;
    INSERT INTO authors (id, email, google_subject, handle, first_name, referral_source, setup_step, sample_completed)
    VALUES (v_author, 'bench-' || a || '-' || v_author || '@example.test', 'bench-' || v_author,
            'bench-' || substr(v_author::text, 1, 18), 'Bench', 'Benchmark', 5, true);

    v_asset := gen_random_uuid();
    INSERT INTO assets (id, owner_author_id, storage_key, mime_type, size_bytes)
    VALUES (v_asset, v_author, 'bench/' || v_asset, 'image/webp', 2048);

    FOR i IN 1..(CASE WHEN a = 1 THEN 1000 ELSE 200 END) LOOP
      v_post := gen_random_uuid();
      v_state := CASE WHEN i <= 950 THEN 1 ELSE 2 END;
      v_pub_at := CASE WHEN i <= 800 THEN now() - (i || ' minutes')::interval ELSE NULL END;
      v_slug := CASE WHEN v_pub_at IS NOT NULL THEN 'bench-post-' || a || '-' || i ELSE NULL END;

      INSERT INTO posts (id, author_id, slug, lifecycle_state_code, featured_position, revision, updated_at, first_published_at)
      VALUES (
        v_post,
        v_author,
        v_slug,
        v_state,
        CASE WHEN a = 1 AND i IN (1, 2, 3) THEN i ELSE NULL END,
        1,
        now() - (i || ' seconds')::interval,
        v_pub_at
      );

      IF v_slug IS NOT NULL THEN
        INSERT INTO post_slug_claims (author_id, slug, post_id) VALUES (v_author, v_slug, v_post);
      END IF;

      INSERT INTO working_drafts (post_id, author_id, title, description, thumbnail_asset_id, blocks)
      VALUES (
        v_post,
        v_author,
        'Benchmark Post ' || i,
        'Description for benchmark post ' || i,
        v_asset,
        jsonb_build_array(jsonb_build_object('id', 'b1', 'type', 'text', 'text', 'Body text ' || i))
      );

      IF v_pub_at IS NOT NULL THEN
        INSERT INTO publications (post_id, author_id, source_revision, title, description, blocks, summary, cover_asset_id, reader_theme_code, wide, content_format_version)
        VALUES (
          v_post,
          v_author,
          1,
          'Benchmark Post ' || i,
          'Description for benchmark post ' || i,
          jsonb_build_array(jsonb_build_object('id', 'b1', 'type', 'text', 'text', 'Body text ' || i)),
          'Body text ' || i,
          v_asset,
          2,
          false,
          1
        );
        INSERT INTO publication_assets (post_id, author_id, asset_id) VALUES (v_post, v_author, v_asset);
        INSERT INTO publication_tags (post_id, tag_id, label, position)
        VALUES (v_post, v_tag_ids[((i - 1) % 10) + 1], 'Bench Tag ' || (((i - 1) % 10) + 1), 1);
      END IF;
    END LOOP;
  END LOOP;
END $$;

ANALYZE authors;
ANALYZE posts;
ANALYZE post_slug_claims;
ANALYZE working_drafts;
ANALYZE publications;
ANALYZE publication_tags;
ANALYZE publication_assets;
ANALYZE tags;
ANALYZE assets;

PREPARE plan_dashboard(uuid) AS
SELECT p.id, p.revision, p.lifecycle_state_code, p.featured_position, p.updated_at, d.title,
       l.post_id IS NOT NULL AS published
FROM posts p
JOIN working_drafts d ON d.post_id = p.id
LEFT JOIN publications l ON l.post_id = p.id
WHERE p.author_id = $1 AND p.lifecycle_state_code IN (1, 2)
ORDER BY p.updated_at DESC, p.id DESC
LIMIT 51;

PREPARE plan_wall(uuid) AS
SELECT p.id, p.slug, p.first_published_at, p.featured_position, l.title, l.description, l.summary, l.cover_asset_id
FROM posts p
JOIN publications l ON p.id = l.post_id AND p.author_id = l.author_id
WHERE p.author_id = $1
  AND p.lifecycle_state_code = 1
  AND p.slug IS NOT NULL
  AND p.first_published_at IS NOT NULL
ORDER BY p.first_published_at DESC, p.id DESC
LIMIT 21;

PREPARE plan_wall_tag(uuid, text) AS
SELECT p.id, p.slug, p.first_published_at, p.featured_position, l.title, l.description, l.summary, l.cover_asset_id
FROM posts p
JOIN publications l ON p.id = l.post_id AND p.author_id = l.author_id
WHERE p.author_id = $1
  AND p.lifecycle_state_code = 1
  AND p.slug IS NOT NULL
  AND p.first_published_at IS NOT NULL
  AND EXISTS (
    SELECT 1 FROM publication_tags pt
    JOIN tags t ON pt.tag_id = t.id
    WHERE pt.post_id = p.id AND t.slug = $2
  )
ORDER BY p.first_published_at DESC, p.id DESC
LIMIT 21;

PREPARE plan_article(uuid, text) AS
SELECT p.id, p.slug, p.first_published_at, l.title
FROM posts p
JOIN publications l ON p.id = l.post_id AND p.author_id = l.author_id
WHERE p.author_id = $1
  AND p.lifecycle_state_code = 1
  AND p.slug IS NOT NULL
  AND p.first_published_at IS NOT NULL
  AND p.id = (SELECT post_id FROM post_slug_claims WHERE author_id = $1 AND slug = $2);

\echo '=== Plan 1: Owner dashboard keyset page (50 rows out of 1000) ==='
EXPLAIN (ANALYZE, BUFFERS) EXECUTE plan_dashboard('00000000-0000-4000-8000-000000000001');

\echo '=== Plan 2: Public wall unfiltered keyset page (20 rows out of 800 live) ==='
EXPLAIN (ANALYZE, BUFFERS) EXECUTE plan_wall('00000000-0000-4000-8000-000000000001');

\echo '=== Plan 3: Public wall tag-filtered keyset page (20 rows) ==='
EXPLAIN (ANALYZE, BUFFERS) EXECUTE plan_wall_tag('00000000-0000-4000-8000-000000000001', 'bench-tag-1');

\echo '=== Plan 4: Public article lookup by author + slug claim ==='
EXPLAIN (ANALYZE, BUFFERS) EXECUTE plan_article('00000000-0000-4000-8000-000000000001', 'bench-post-1-400');

\echo '=== Latency distribution (100 iterations each) ==='
DO $$
DECLARE
  v_author uuid := '00000000-0000-4000-8000-000000000001';
  v_tag text := 'bench-tag-1';
  v_wall_ms double precision[];
  v_tag_ms double precision[];
  v_dash_ms double precision[];
  t0 timestamptz;
  t1 timestamptz;
  i int;
  v_cnt int;
  p50_wall double precision;
  p95_wall double precision;
  p50_tag double precision;
  p95_tag double precision;
  p50_dash double precision;
  p95_dash double precision;
BEGIN
  FOR i IN 1..100 LOOP
    t0 := clock_timestamp();
    SELECT count(*) INTO v_cnt FROM (
      SELECT p.id FROM posts p JOIN working_drafts d ON d.post_id = p.id LEFT JOIN publications l ON l.post_id = p.id
      WHERE p.author_id = v_author AND p.lifecycle_state_code IN (1, 2)
      ORDER BY p.updated_at DESC, p.id DESC LIMIT 51
    ) q;
    t1 := clock_timestamp();
    v_dash_ms := array_append(v_dash_ms, extract(epoch FROM (t1 - t0)) * 1000.0);

    t0 := clock_timestamp();
    SELECT count(*) INTO v_cnt FROM (
      SELECT p.id FROM posts p JOIN publications l ON p.id = l.post_id AND p.author_id = l.author_id
      WHERE p.author_id = v_author AND p.lifecycle_state_code = 1
        AND p.slug IS NOT NULL AND p.first_published_at IS NOT NULL
      ORDER BY p.first_published_at DESC, p.id DESC LIMIT 21
    ) q;
    t1 := clock_timestamp();
    v_wall_ms := array_append(v_wall_ms, extract(epoch FROM (t1 - t0)) * 1000.0);

    t0 := clock_timestamp();
    SELECT count(*) INTO v_cnt FROM (
      SELECT p.id FROM posts p JOIN publications l ON p.id = l.post_id AND p.author_id = l.author_id
      WHERE p.author_id = v_author AND p.lifecycle_state_code = 1
        AND p.slug IS NOT NULL AND p.first_published_at IS NOT NULL
        AND EXISTS (
          SELECT 1 FROM publication_tags pt JOIN tags t ON pt.tag_id = t.id
          WHERE pt.post_id = p.id AND t.slug = v_tag
        )
      ORDER BY p.first_published_at DESC, p.id DESC LIMIT 21
    ) q;
    t1 := clock_timestamp();
    v_tag_ms := array_append(v_tag_ms, extract(epoch FROM (t1 - t0)) * 1000.0);
  END LOOP;

  SELECT percentile_cont(0.50) WITHIN GROUP (ORDER BY x),
         percentile_cont(0.95) WITHIN GROUP (ORDER BY x)
  INTO p50_dash, p95_dash FROM unnest(v_dash_ms) AS x;

  SELECT percentile_cont(0.50) WITHIN GROUP (ORDER BY x),
         percentile_cont(0.95) WITHIN GROUP (ORDER BY x)
  INTO p50_wall, p95_wall FROM unnest(v_wall_ms) AS x;

  SELECT percentile_cont(0.50) WITHIN GROUP (ORDER BY x),
         percentile_cont(0.95) WITHIN GROUP (ORDER BY x)
  INTO p50_tag, p95_tag FROM unnest(v_tag_ms) AS x;

  RAISE NOTICE 'Dashboard keyset (ms): p50=%, p95=%', round(p50_dash::numeric, 3), round(p95_dash::numeric, 3);
  RAISE NOTICE 'Wall unfiltered (ms): p50=%, p95=%', round(p50_wall::numeric, 3), round(p95_wall::numeric, 3);
  RAISE NOTICE 'Wall tag-filtered (ms): p50=%, p95=%', round(p50_tag::numeric, 3), round(p95_tag::numeric, 3);
END $$;

ROLLBACK;
