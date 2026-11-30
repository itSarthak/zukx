CREATE TABLE authors (
    id uuid PRIMARY KEY,
    email text NOT NULL UNIQUE CHECK (email <> '' AND email = lower(btrim(email))),
    google_subject text NOT NULL CHECK (btrim(google_subject) <> ''),
    handle text UNIQUE CHECK (handle ~ '^[a-z][a-z0-9-]{2,29}$'),
    first_name varchar(80),
    last_name varchar(80),
    referral_source varchar(160),
    intended_use_codes integer[] NOT NULL DEFAULT '{}',
    setup_step smallint NOT NULL DEFAULT 1 CHECK (setup_step BETWEEN 1 AND 5),
    sample_completed boolean NOT NULL DEFAULT false,
    bio text NOT NULL DEFAULT '',
    visibility_code smallint NOT NULL DEFAULT 1 CHECK (visibility_code IN (1, 2)),
    profile_image_asset_id uuid,
    wall_cover_asset_id uuid,
    created_at timestamptz NOT NULL DEFAULT now(),
    CHECK (intended_use_codes <@ ARRAY[1, 2, 3, 4, 5] AND cardinality(intended_use_codes) <= 5)
);

CREATE TABLE assets (
    id uuid PRIMARY KEY,
    owner_author_id uuid NOT NULL REFERENCES authors(id),
    storage_key text NOT NULL UNIQUE CHECK (btrim(storage_key) <> ''),
    mime_type text NOT NULL CHECK (btrim(mime_type) <> ''),
    size_bytes bigint NOT NULL CHECK (size_bytes > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (owner_author_id, id)
);

ALTER TABLE authors
    ADD FOREIGN KEY (id, profile_image_asset_id) REFERENCES assets(owner_author_id, id),
    ADD FOREIGN KEY (id, wall_cover_asset_id) REFERENCES assets(owner_author_id, id);

CREATE TABLE posts (
    id uuid PRIMARY KEY,
    author_id uuid NOT NULL REFERENCES authors(id),
    slug text CHECK (slug ~ '^[a-z0-9]+(-[a-z0-9]+)*$'),
    lifecycle_state_code smallint NOT NULL DEFAULT 1 CHECK (lifecycle_state_code IN (1, 2, 3)),
    featured_position smallint CHECK (featured_position BETWEEN 1 AND 3),
    revision bigint NOT NULL DEFAULT 1 CHECK (revision > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    first_published_at timestamptz,
    UNIQUE (author_id, id),
    UNIQUE (author_id, slug),
    CHECK (featured_position IS NULL OR lifecycle_state_code = 1)
);

CREATE TABLE post_slug_claims (
    author_id uuid NOT NULL,
    slug text NOT NULL CHECK (slug ~ '^[a-z0-9]+(-[a-z0-9]+)*$'),
    post_id uuid NOT NULL,
    PRIMARY KEY (author_id, slug),
    UNIQUE (author_id, slug, post_id),
    FOREIGN KEY (author_id, post_id) REFERENCES posts(author_id, id)
);

ALTER TABLE posts
    ADD FOREIGN KEY (author_id, slug, id) REFERENCES post_slug_claims(author_id, slug, post_id)
        DEFERRABLE INITIALLY DEFERRED;

CREATE FUNCTION has_distinct_block_ids(document jsonb) RETURNS boolean
LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE
RETURN CASE WHEN jsonb_typeof(document) <> 'array' THEN false ELSE
    (SELECT count(*) = count(DISTINCT block ->> 'id')
       AND coalesce(bool_and(jsonb_typeof(block -> 'id') = 'string' AND btrim(block ->> 'id') <> ''), true)
     FROM jsonb_array_elements(document) AS blocks(block))
END;

CREATE FUNCTION distinct_intended_uses(codes integer[]) RETURNS boolean
LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE
RETURN (SELECT count(*) = count(DISTINCT code) FROM unnest(codes) AS uses(code));

ALTER TABLE authors ADD CHECK (distinct_intended_uses(intended_use_codes));

CREATE FUNCTION valid_draft_tags(labels text[]) RETURNS boolean
LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE
RETURN (SELECT count(*) = count(DISTINCT nullif(lower(regexp_replace(btrim(label), '\s+', ' ', 'g')), ''))
        FROM unnest(labels) AS tags(label));

CREATE TABLE working_drafts (
    post_id uuid PRIMARY KEY,
    author_id uuid NOT NULL,
    title varchar(180) NOT NULL DEFAULT '',
    description text NOT NULL DEFAULT '',
    thumbnail_asset_id uuid,
    blocks jsonb NOT NULL DEFAULT '[]' CHECK (has_distinct_block_ids(blocks)),
    tag_labels text[] NOT NULL DEFAULT '{}' CHECK (cardinality(tag_labels) <= 5 AND valid_draft_tags(tag_labels)),
    canonical_url_override text CHECK (canonical_url_override ~ '^https://[^[:space:]]+$'),
    reader_theme_code smallint NOT NULL DEFAULT 1 CHECK (reader_theme_code > 0),
    wide boolean NOT NULL DEFAULT false,
    content_format_version smallint NOT NULL DEFAULT 1 CHECK (content_format_version > 0),
    UNIQUE (author_id, post_id),
    FOREIGN KEY (author_id, post_id) REFERENCES posts(author_id, id),
    FOREIGN KEY (author_id, thumbnail_asset_id) REFERENCES assets(owner_author_id, id)
);

CREATE TABLE publications (
    post_id uuid PRIMARY KEY,
    author_id uuid NOT NULL,
    source_revision bigint NOT NULL CHECK (source_revision > 0),
    published_at timestamptz NOT NULL DEFAULT now(),
    title varchar(180) NOT NULL CHECK (btrim(title) <> ''),
    description text NOT NULL CHECK (btrim(description) <> ''),
    blocks jsonb NOT NULL CHECK (has_distinct_block_ids(blocks) AND blocks <> '[]'::jsonb),
    summary text NOT NULL,
    cover_asset_id uuid,
    canonical_url_override text CHECK (canonical_url_override ~ '^https://[^[:space:]]+$'),
    reader_theme_code smallint NOT NULL CHECK (reader_theme_code > 0),
    wide boolean NOT NULL,
    content_format_version smallint NOT NULL CHECK (content_format_version > 0),
    UNIQUE (author_id, post_id),
    FOREIGN KEY (author_id, post_id) REFERENCES posts(author_id, id),
    FOREIGN KEY (author_id, cover_asset_id) REFERENCES assets(owner_author_id, id)
);

CREATE TABLE draft_assets (
    post_id uuid NOT NULL,
    author_id uuid NOT NULL,
    asset_id uuid NOT NULL,
    PRIMARY KEY (post_id, asset_id),
    FOREIGN KEY (author_id, post_id) REFERENCES working_drafts(author_id, post_id) ON DELETE CASCADE,
    FOREIGN KEY (author_id, asset_id) REFERENCES assets(owner_author_id, id)
);

CREATE TABLE publication_assets (
    post_id uuid NOT NULL,
    author_id uuid NOT NULL,
    asset_id uuid NOT NULL,
    PRIMARY KEY (post_id, asset_id),
    FOREIGN KEY (author_id, post_id) REFERENCES publications(author_id, post_id) ON DELETE CASCADE,
    FOREIGN KEY (author_id, asset_id) REFERENCES assets(owner_author_id, id)
);

CREATE TABLE tags (
    id uuid PRIMARY KEY,
    normalized_name text NOT NULL UNIQUE CHECK (normalized_name <> ''),
    slug text NOT NULL UNIQUE CHECK (slug <> '')
);

CREATE TABLE publication_tags (
    post_id uuid NOT NULL REFERENCES publications(post_id) ON DELETE CASCADE,
    tag_id uuid NOT NULL REFERENCES tags(id),
    label text NOT NULL CHECK (btrim(label) <> ''),
    position smallint NOT NULL CHECK (position BETWEEN 1 AND 5),
    PRIMARY KEY (post_id, tag_id),
    UNIQUE (post_id, position)
);

CREATE FUNCTION require_post_documents(target uuid) RETURNS void
LANGUAGE plpgsql AS $$
DECLARE
    post posts%ROWTYPE;
    has_draft boolean;
    live_source_revision bigint;
BEGIN
    SELECT * INTO post FROM posts WHERE id = target;
    IF NOT FOUND THEN
        RETURN;
    END IF;

    SELECT EXISTS(SELECT 1 FROM working_drafts WHERE post_id = target) INTO has_draft;
    SELECT source_revision INTO live_source_revision FROM publications WHERE post_id = target;

    IF has_draft <> (post.lifecycle_state_code <> 3)
       OR (live_source_revision IS NOT NULL AND
           (post.lifecycle_state_code <> 1 OR post.slug IS NULL OR post.first_published_at IS NULL
            OR live_source_revision > post.revision))
       OR (post.featured_position IS NOT NULL AND live_source_revision IS NULL) THEN
        RAISE EXCEPTION 'Invalid post document lifecycle'
            USING ERRCODE = 'check_violation';
    END IF;
END;
$$;

CREATE FUNCTION check_post_documents() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'DELETE' THEN
        PERFORM require_post_documents((to_jsonb(NEW) ->> TG_ARGV[0])::uuid);
    END IF;
    IF TG_OP <> 'INSERT' AND
       (TG_OP = 'DELETE' OR to_jsonb(OLD) ->> TG_ARGV[0] IS DISTINCT FROM to_jsonb(NEW) ->> TG_ARGV[0]) THEN
        PERFORM require_post_documents((to_jsonb(OLD) ->> TG_ARGV[0])::uuid);
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER post_documents
    AFTER INSERT OR UPDATE OR DELETE ON posts DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_post_documents('id');

CREATE CONSTRAINT TRIGGER draft_lifecycle
    AFTER INSERT OR UPDATE OR DELETE ON working_drafts DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_post_documents('post_id');

CREATE CONSTRAINT TRIGGER publication_lifecycle
    AFTER INSERT OR UPDATE OR DELETE ON publications DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_post_documents('post_id');

CREATE UNIQUE INDEX posts_featured_position ON posts (author_id, featured_position)
    WHERE featured_position IS NOT NULL;
CREATE INDEX posts_dashboard ON posts (author_id, updated_at DESC, id DESC)
    WHERE lifecycle_state_code IN (1, 2);
CREATE INDEX posts_wall ON posts (author_id, first_published_at DESC, id DESC)
    WHERE lifecycle_state_code = 1 AND first_published_at IS NOT NULL;
CREATE INDEX post_slug_claims_post ON post_slug_claims (post_id);
CREATE INDEX publication_tags_by_tag ON publication_tags (tag_id, post_id);
CREATE INDEX draft_assets_by_asset ON draft_assets (asset_id);
CREATE INDEX publication_assets_by_asset ON publication_assets (asset_id);
CREATE INDEX authors_profile_asset ON authors (profile_image_asset_id) WHERE profile_image_asset_id IS NOT NULL;
CREATE INDEX authors_wall_asset ON authors (wall_cover_asset_id) WHERE wall_cover_asset_id IS NOT NULL;
CREATE INDEX drafts_thumbnail_asset ON working_drafts (thumbnail_asset_id) WHERE thumbnail_asset_id IS NOT NULL;
CREATE INDEX publications_cover_asset ON publications (cover_asset_id) WHERE cover_asset_id IS NOT NULL;
