-- Realtime keeps its own bookkeeping in _realtime. Runs once when the Supabase database is created.
\set pguser `echo "$POSTGRES_USER"`

create schema if not exists _realtime;
alter schema _realtime owner to :pguser;
