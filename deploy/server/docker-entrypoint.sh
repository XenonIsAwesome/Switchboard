#!/bin/sh
# First start of `run`: create the database and print the one-time gateway token (P1). It appears once in `docker compose logs server`.
set -e
if [ -n "${SB_BIND_HOST:-}" ] && [ "$SB_BIND_HOST" != "127.0.0.1" ] && [ "${SB_TLS_FRONT:-}" != "yes" ]; then
  echo "WARNING: the server is published on $SB_BIND_HOST over plain HTTP. Put HTTPS in front of it (docker compose --profile https, or your own proxy) and set SB_TLS_FRONT=yes; bearer tokens travel in the clear otherwise (X1)." >&2
fi
if [ "$1" = "run" ] && [ ! -f /data/.initialized ]; then
  switchboard-server init -config /etc/switchboard/server.toml
  touch /data/.initialized
fi
exec switchboard-server "$@"
