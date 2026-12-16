ALTER TABLE publications ADD COLUMN read_seconds integer CHECK (read_seconds >= 0);

-- The cookie-less fingerprint fallback was removed; nothing reads or writes this table any more.
DROP TABLE visitor_aliases;
