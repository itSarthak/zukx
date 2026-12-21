-- Personal access tokens an author gives to an AI agent. Only the SHA-256 of a token is stored.
CREATE TABLE access_tokens (
    id uuid PRIMARY KEY,
    author_id uuid NOT NULL REFERENCES authors(id) ON DELETE CASCADE,
    name text NOT NULL CHECK (name = btrim(name) AND char_length(name) BETWEEN 1 AND 60),
    token_hash bytea NOT NULL UNIQUE CHECK (octet_length(token_hash) = 32),
    -- The first characters of the token, so the owner can tell tokens apart.
    token_prefix text NOT NULL CHECK (char_length(token_prefix) = 12),
    scopes text[] NOT NULL CHECK (
        cardinality(scopes) BETWEEN 1 AND 3
        AND scopes <@ ARRAY['posts:read', 'posts:write', 'posts:publish']),
    created_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL,
    last_used_at timestamptz,
    revoked_at timestamptz
);
CREATE INDEX access_tokens_by_author ON access_tokens (author_id, created_at DESC);
