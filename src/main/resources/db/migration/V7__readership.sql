-- Unique views and reads. One row per (post, visitor): the key has no date, so "unique" means
-- lifetime distinct visitors. A visitor id is 'u_<account uuid>' or 'a_<anonymous cookie uuid>'.
CREATE TABLE post_views (
    post_id uuid NOT NULL REFERENCES posts(id),
    visitor_id varchar(40) NOT NULL CHECK (visitor_id ~ '^[ua]_[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$'),
    visitor_type varchar(4) NOT NULL CHECK (visitor_type IN ('user', 'anon')),
    first_viewed_at timestamptz NOT NULL DEFAULT now(),
    last_viewed_at timestamptz NOT NULL DEFAULT now(),
    view_count integer NOT NULL DEFAULT 1 CHECK (view_count > 0),
    PRIMARY KEY (post_id, visitor_id)
);
-- Used when an anonymous visitor signs in and their rows move to the account.
CREATE INDEX post_views_by_visitor ON post_views (visitor_id);

CREATE TABLE post_engagement (
    post_id uuid NOT NULL REFERENCES posts(id),
    visitor_id varchar(40) NOT NULL CHECK (visitor_id ~ '^[ua]_[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$'),
    first_viewed_at timestamptz NOT NULL DEFAULT now(),
    last_pinged_at timestamptz NOT NULL DEFAULT now(),
    max_scroll_percent smallint NOT NULL DEFAULT 0 CHECK (max_scroll_percent BETWEEN 0 AND 100),
    active_seconds integer NOT NULL DEFAULT 0 CHECK (active_seconds >= 0),
    is_read boolean NOT NULL DEFAULT false,
    read_at timestamptz,
    PRIMARY KEY (post_id, visitor_id),
    CHECK (is_read = (read_at IS NOT NULL))
);
CREATE INDEX post_engagement_by_visitor ON post_engagement (visitor_id);

-- Cached counters, kept apart from posts so counting never touches the row that publish,
-- unpublish and archive lock.
CREATE TABLE post_stats (
    post_id uuid PRIMARY KEY REFERENCES posts(id),
    unique_views bigint NOT NULL DEFAULT 0 CHECK (unique_views >= 0),
    reads bigint NOT NULL DEFAULT 0 CHECK (reads >= 0)
);
