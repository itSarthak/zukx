-- Same-day fallback for guests whose browser does not keep our cookie. The frontend sends a keyed
-- hash of (day, IP, User-Agent), never the IP itself; the first anonymous id seen for that hash
-- becomes the id every cookie-less request from it is counted under. The hash changes every day,
-- so rows older than a couple of days are useless and are pruned as new ones are written.
CREATE TABLE visitor_aliases (
    fingerprint char(64) PRIMARY KEY CHECK (fingerprint ~ '^[0-9a-f]{64}$'),
    visitor_id uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX visitor_aliases_by_age ON visitor_aliases (created_at);
