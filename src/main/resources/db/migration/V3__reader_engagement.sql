-- Reader engagement: likes, threaded comments, bookmarks, notifications, live-signal outbox.
-- Readers are authors rows (handle may stay NULL). Visibility is derived at read time.

ALTER TABLE authors
    ADD COLUMN display_name varchar(80),
    ADD COLUMN live_activity_toasts boolean NOT NULL DEFAULT false;

CREATE TABLE post_likes (
    post_id uuid NOT NULL REFERENCES posts(id),
    author_id uuid NOT NULL REFERENCES authors(id),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (post_id, author_id)
);
CREATE INDEX post_likes_by_post ON post_likes (post_id);
CREATE INDEX post_likes_by_author ON post_likes (author_id);

CREATE TABLE comments (
    id uuid PRIMARY KEY,
    post_id uuid NOT NULL REFERENCES posts(id),
    author_id uuid NOT NULL REFERENCES authors(id),
    parent_id uuid,
    body text NOT NULL CHECK (char_length(body) <= 5000),
    request_fingerprint bytea NOT NULL CHECK (octet_length(request_fingerprint) = 32),
    created_at timestamptz NOT NULL DEFAULT now(),
    removed_at timestamptz,
    UNIQUE (post_id, id),
    CHECK (parent_id IS NULL OR parent_id <> id),
    CHECK (removed_at IS NULL OR body = ''),
    FOREIGN KEY (post_id, parent_id) REFERENCES comments (post_id, id)
);
CREATE INDEX comments_roots ON comments (post_id, created_at, id) WHERE parent_id IS NULL;
CREATE INDEX comments_children ON comments (post_id, parent_id, created_at, id)
    WHERE parent_id IS NOT NULL;
CREATE INDEX comments_by_author ON comments (author_id);

CREATE TABLE comment_likes (
    comment_id uuid NOT NULL,
    author_id uuid NOT NULL REFERENCES authors(id),
    post_id uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (comment_id, author_id),
    FOREIGN KEY (post_id, comment_id) REFERENCES comments (post_id, id)
);
CREATE INDEX comment_likes_by_comment ON comment_likes (comment_id);

CREATE TABLE bookmarks (
    author_id uuid NOT NULL REFERENCES authors(id),
    post_id uuid NOT NULL REFERENCES posts(id),
    seq bigint GENERATED ALWAYS AS IDENTITY,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (author_id, post_id)
);
CREATE INDEX bookmarks_by_author_seq ON bookmarks (author_id, seq DESC);

CREATE TABLE notifications (
    id uuid PRIMARY KEY,
    seq bigint GENERATED ALWAYS AS IDENTITY,
    recipient_id uuid NOT NULL REFERENCES authors(id),
    actor_id uuid NOT NULL REFERENCES authors(id),
    kind_code smallint NOT NULL CHECK (kind_code IN (1, 2)),
    post_id uuid NOT NULL,
    comment_id uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    read_at timestamptz,
    CHECK (actor_id <> recipient_id),
    UNIQUE (recipient_id, comment_id),
    FOREIGN KEY (post_id, comment_id) REFERENCES comments (post_id, id)
);
CREATE INDEX notifications_inbox ON notifications (recipient_id, seq DESC);
CREATE INDEX notifications_unread ON notifications (recipient_id) WHERE read_at IS NULL;

CREATE TABLE notification_outbox (
    notification_id uuid PRIMARY KEY REFERENCES notifications(id) ON DELETE CASCADE,
    state smallint NOT NULL DEFAULT 1 CHECK (state IN (1, 2, 3, 4)),
    attempts smallint NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 4),
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    lease_token uuid,
    lease_expires_at timestamptz,
    published_at timestamptz,
    last_error_code text,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX notification_outbox_claim ON notification_outbox (next_attempt_at, notification_id)
    WHERE state = 1;
CREATE INDEX notification_outbox_terminal ON notification_outbox (created_at) WHERE state <> 1;

CREATE TABLE author_activity_signals (
    id uuid PRIMARY KEY,
    author_id uuid NOT NULL REFERENCES authors(id),
    post_id uuid NOT NULL REFERENCES posts(id),
    kind_code smallint NOT NULL DEFAULT 1 CHECK (kind_code = 1),
    state smallint NOT NULL DEFAULT 1 CHECK (state IN (1, 2, 3)),
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX author_activity_signals_pending ON author_activity_signals (created_at) WHERE state = 1;
