#!/usr/bin/env bash
# Starts the backend for local development: Postgres, MinIO, optionally a local Supabase Realtime,
# then Quarkus in dev mode on JDK 21.
#
#   scripts/dev.sh               Postgres + MinIO; the live signal is a no-op (the dev default)
#   scripts/dev.sh --realtime    also start local Supabase Realtime and really send live signals
#   scripts/dev.sh --noop        go back to the no-op signal (removes the block --realtime added)
#   scripts/dev.sh --setup-only  do everything except start Quarkus
#
# Settings live in the git-ignored backend/.env, which Quarkus reads on start. This script only ever
# touches two things in it: the block between the "zukx local realtime" markers, and a generated
# ZUKX_NOTIFICATION_BOUNDARY_SECRET if none is set. It never prints a secret.
set -euo pipefail

cd "$(dirname "$0")/.."
ENV_FILE=.env
BEGIN="# >>> zukx local realtime (managed by scripts/dev.sh)"
END="# <<< zukx local realtime"
mode=default
setup_only=false
for arg in "$@"; do
  case "$arg" in
    --realtime) mode=realtime ;;
    --noop) mode=noop ;;
    --setup-only) setup_only=true ;;
    -h | --help) sed -n '2,13p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "Unknown option: $arg (try --help)" >&2; exit 2 ;;
  esac
done

say() { printf '\033[1m==> %s\033[0m\n' "$*"; }

# The pre-commit hook and google-java-format need JDK 21; a newer default JDK breaks them.
if [ -x /usr/libexec/java_home ] && JAVA_HOME="$(/usr/libexec/java_home -v 21 2>/dev/null)"; then
  export JAVA_HOME
  export PATH="$JAVA_HOME/bin:$PATH"
fi
if ! java -version 2>&1 | grep -q 'version "21'; then
  echo "JDK 21 is required. Set JAVA_HOME to a JDK 21 and run again." >&2
  exit 1
fi

[ -f "$ENV_FILE" ] || { cp .env.example "$ENV_FILE"; say "Created $ENV_FILE from .env.example; fill in the replace-with-... values"; }

if ! grep -Eq '^ZUKX_NOTIFICATION_BOUNDARY_SECRET=.+' "$ENV_FILE"; then
  say "Generating ZUKX_NOTIFICATION_BOUNDARY_SECRET"
  sed -i.bak '/^ZUKX_NOTIFICATION_BOUNDARY_SECRET=/d' "$ENV_FILE" && rm -f "$ENV_FILE.bak"
  printf 'ZUKX_NOTIFICATION_BOUNDARY_SECRET=%s\n' "$(openssl rand -base64 48 | tr -d '\n')" >> "$ENV_FILE"
fi

drop_block() {
  awk -v b="$BEGIN" -v e="$END" '$0==b{skip=1} !skip{print} $0==e{skip=0}' "$ENV_FILE" > "$ENV_FILE.tmp"
  mv "$ENV_FILE.tmp" "$ENV_FILE"
}

say "Starting Postgres and MinIO"
docker compose up -d --wait postgres minio
docker compose run --rm minio-init >/dev/null

case "$mode" in
  realtime)
    say "Starting local Supabase Realtime (the first start pulls about 2.3 GB)"
    docker compose --profile supabase up -d --wait
    say "Applying the private-channel policy (safe to repeat)"
    if ! docker compose --profile supabase exec -T supabase-db psql -U supabase_admin -d postgres \
      -v ON_ERROR_STOP=1 < scripts/supabase-realtime-policy.sql >/dev/null; then
      echo "The policy could not be applied. Realtime creates its tables on first start; wait a" >&2
      echo "few seconds and run this again." >&2
      exit 1
    fi
    service_key="$(python3 scripts/supabase-local-keys.py | sed -n 's/^SERVICE_ROLE_KEY=//p')"
    drop_block
    {
      echo "$BEGIN"
      echo "ZUKX_REALTIME_BROADCASTER=supabase"
      echo "SUPABASE_URL=http://127.0.0.1:54321"
      echo "SUPABASE_PUBLISHER_KEY=$service_key"
      echo "$END"
    } >> "$ENV_FILE"
    say "Live signals are on. The frontend needs the matching values (README, 'Local Supabase Realtime')."
    ;;
  noop)
    drop_block
    say "Live signals are a no-op again"
    ;;
esac

port="$(sed -n 's/^PORT=//p' "$ENV_FILE" | tail -1)"
say "Backend: http://127.0.0.1:${port:-8080}  (Ctrl+C to stop; containers keep running)"
if $setup_only; then
  exit 0
fi
exec ./mvnw quarkus:dev
