-- Private live-inbox access for local Supabase Realtime. Run after Realtime has started once,
-- because Realtime creates realtime.messages itself:
--   docker compose --profile supabase exec -T supabase-db psql -U supabase_admin -d postgres \
--     -v ON_ERROR_STOP=1 < scripts/supabase-realtime-policy.sql
-- A signed-in account may receive broadcasts only on its own topic, and browsers may not send.
drop policy if exists "read own notifications topic" on realtime.messages;

create policy "read own notifications topic"
on realtime.messages
for select
to authenticated
using (
  realtime.messages.extension = 'broadcast'
  and (select realtime.topic()) = 'notifications:' || (select auth.uid())::text
);
