#!/usr/bin/env bash
# Builds the three Render environment variables that turn on the live notification signal, from
# the values the notification worker already uses, and puts them on the clipboard so you can paste
# them into Render (Environment > Edit as text). Secrets are never printed in full.
#
#   scripts/render-env.sh                      reads ../notification-worker/.env
#   scripts/render-env.sh path/to/worker.env   reads another file (for example your Koyeb values)
#   scripts/render-env.sh --print              print the block instead of copying it
#   scripts/render-env.sh --boundary-secret    also add a fresh ZUKX_NOTIFICATION_BOUNDARY_SECRET
#
# Without a file argument it falls back to SUPABASE_URL and SUPABASE_PUBLISHER_KEY in your shell.
set -euo pipefail

cd "$(dirname "$0")/.."
file=../notification-worker/.env
print=false
boundary=false
for arg in "$@"; do
  case "$arg" in
    --print) print=true ;;
    --boundary-secret) boundary=true ;;
    -h | --help) sed -n '2,12p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    -*) echo "Unknown option: $arg (try --help)" >&2; exit 2 ;;
    *) file="$arg" ;;
  esac
done

# Read two names from the file without executing it.
read_var() {
  [ -f "$file" ] || return 0
  sed -n "s/^[[:space:]]*$1=//p" "$file" | tail -1 | sed -e "s/^[\"']//" -e "s/[\"']\$//" -e 's/[[:space:]]*#.*$//'
}
url="$(read_var SUPABASE_URL)"
key="$(read_var SUPABASE_PUBLISHER_KEY)"
url="${url:-${SUPABASE_URL:-}}"
key="${key:-${SUPABASE_PUBLISHER_KEY:-}}"

fail=false
if [ -z "$url" ] || [ -z "$key" ]; then
  echo "Could not find SUPABASE_URL and SUPABASE_PUBLISHER_KEY in $file or the environment." >&2
  fail=true
fi
if [ -n "$url" ] && [[ "$url" != https://* ]]; then
  echo "SUPABASE_URL ($url) is not an https address, so it is probably your LOCAL worker file." >&2
  echo "Use the values from the deployed worker (Koyeb > service > Environment) instead:" >&2
  echo "  SUPABASE_URL=https://<ref>.supabase.co SUPABASE_PUBLISHER_KEY=... $0" >&2
  fail=true
fi
if [ -n "$url" ] && [[ "$url" =~ ^https://[^/]+/.+ ]]; then
  echo "SUPABASE_URL must be the bare origin (no path): https://<ref>.supabase.co" >&2
  fail=true
fi
$fail && exit 1

block="ZUKX_REALTIME_BROADCASTER=supabase
SUPABASE_URL=${url%/}
SUPABASE_PUBLISHER_KEY=$key"
if $boundary; then
  block="$block
ZUKX_NOTIFICATION_BOUNDARY_SECRET=$(openssl rand -base64 48 | tr -d '\n')"
fi

mask() { printf '%s…%s' "${1:0:10}" "${1: -4}"; }
echo "Render environment block:"
echo "  ZUKX_REALTIME_BROADCASTER=supabase"
echo "  SUPABASE_URL=${url%/}"
echo "  SUPABASE_PUBLISHER_KEY=$(mask "$key")"
$boundary && echo "  ZUKX_NOTIFICATION_BOUNDARY_SECRET=(new, generated)"

if $print; then
  echo
  echo "$block"
elif command -v pbcopy >/dev/null 2>&1; then
  printf '%s\n' "$block" | pbcopy
  echo "Copied to the clipboard. Paste it into Render, save, and let it redeploy."
elif command -v wl-copy >/dev/null 2>&1; then
  printf '%s\n' "$block" | wl-copy
  echo "Copied to the clipboard. Paste it into Render, save, and let it redeploy."
else
  echo "No clipboard tool found; re-run with --print."
fi
echo "Afterwards: stop the old notification worker so it stops querying Neon."
