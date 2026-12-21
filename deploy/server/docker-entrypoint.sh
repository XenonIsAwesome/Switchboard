#!/bin/sh
# First start of `run`: create the database and print the one-time gateway token (P1). It appears once in `docker compose logs server`.
set -e
if [ "$1" = "run" ] && [ ! -f /data/.initialized ]; then
  switchboard-server init -config /etc/switchboard/server.toml
  touch /data/.initialized
fi
exec switchboard-server "$@"
