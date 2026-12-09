#!/bin/sh
set -e

# Realtime uses an Erlang cookie as its cluster secret. A single local node never shares it,
# so generate a random one on each start unless RELEASE_COOKIE is set.
if [ -z "${RELEASE_COOKIE:-}" ]; then
  RELEASE_COOKIE="$(openssl rand -hex 28)"
  export RELEASE_COOKIE
fi

exec /usr/bin/tini -s -g -- /app/run.sh "$@"
