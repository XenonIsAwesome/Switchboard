#!/bin/sh
# End-to-end test against the real server and coturn in docker compose, with FCM_MODE=fake.
# A headless fake phone (Python, aiortc) pairs, rings, answers, talks, barges in, holds, hangs up, declines, replies,
# meets unavailable and no-answer, and races a second device; the key-swap security test runs too.
set -eu
cd "$(dirname "$0")/.."
C="docker compose -f $PWD/deploy/docker-compose.e2e.yml"
$C up -d --build
trap '$C logs server | tail -50; $C down -v' EXIT
for i in $(seq 1 60); do curl -fsS http://127.0.0.1:18080/healthz >/dev/null 2>&1 && break; sleep 1; done
export SB_E2E_URL=http://127.0.0.1:18080
export SB_E2E_INIT_CMD="$C exec -T server switchboard-server gateway-token -config /nonexistent"
export SB_E2E_LOG_CMD="$C logs --no-log-prefix server"
export SB_E2E_DB_CMD="$C exec -T server sh -c 'cat /data/switchboard.db*'"
cd gateway && python -m pytest tests/test_e2e.py tests/test_mcp.py -q --timeout=120
