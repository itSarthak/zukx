-- Least-privilege role for the notification worker. Run once after Flyway has migrated,
-- connected as the database owner:
--   psql "$DATABASE_URL" -v worker_password="'<secret>'" -f scripts/worker-role.sql
-- The worker reads what it needs for the eligibility check, but it has no privilege on
-- comments.body: the broadcast payload carries only the notification id. It can only change the
-- processing columns of the queue tables, so a leaked worker credential cannot rewrite who a
-- notification or toast is addressed to. The password is required: there is no default.
\if :{?worker_password}
\else
  \echo worker_password is required: see the usage line at the top of this file
  \set ON_ERROR_STOP on
  SELECT 'missing worker_password' AS stop FROM (SELECT 1) AS x WHERE 1 / 0 = 1;
\endif

SELECT NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'zukx_worker') AS create_role \gset
\if :create_role
  CREATE ROLE zukx_worker LOGIN;
\endif
ALTER ROLE zukx_worker PASSWORD :worker_password;

REVOKE ALL ON ALL TABLES IN SCHEMA public FROM zukx_worker;
GRANT USAGE ON SCHEMA public TO zukx_worker;

GRANT SELECT, DELETE ON notification_outbox TO zukx_worker;
GRANT UPDATE (state, attempts, next_attempt_at, lease_token, lease_expires_at, published_at, last_error_code)
  ON notification_outbox TO zukx_worker;
GRANT SELECT (id, recipient_id, post_id, comment_id) ON notifications TO zukx_worker;
GRANT SELECT (id, post_id, removed_at, author_id, parent_id) ON comments TO zukx_worker;
GRANT SELECT (id, author_id, slug, lifecycle_state_code, first_published_at) ON posts TO zukx_worker;
GRANT SELECT (post_id, author_id) ON publications TO zukx_worker;
GRANT SELECT (id, visibility_code, live_activity_toasts) ON authors TO zukx_worker;
GRANT SELECT, DELETE ON author_activity_signals TO zukx_worker;
GRANT UPDATE (state) ON author_activity_signals TO zukx_worker;
