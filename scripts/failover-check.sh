#!/usr/bin/env bash
# Kills the primary for good, promotes the standby, and checks that a guest's order and session are there.
# Needs: SESSION_KEY=something docker compose --profile standby --profile monitoring up
set -euo pipefail
first=http://localhost:8080
second=http://localhost:8081
jar=$(mktemp)
order='{"symbol":"NIMBLO","side":"BUY","type":"LIMIT","price":10000,"quantity":3}'

wait_for() { for _ in $(seq 1 120); do curl -sf "$1" | grep -q "$2" && return; sleep 0.5; done; echo "$1 never said $2" >&2; exit 1; }
place() { curl -sf -b "$jar" -H "Idempotency-Key: 22222222-2222-4333-8444-555555555555" -H 'Content-Type: application/json' -d "$order" "$1/api/orders"; }

wait_for "$first/api/system" '"standby":"IN_SYNC"'
curl -sf -c "$jar" -X POST "$first/api/session" >/dev/null
answer=$(place "$first")

wait_for http://localhost:3000/api/dashboards/uid/exchange 'Replay Exchange'
wait_for 'http://localhost:3000/api/datasources/proxy/uid/prometheus/api/v1/query?query=exchange_commands_total' '"value"'
echo "Grafana shows live numbers"

docker compose rm --stop --force exchange
docker compose exec standby touch /data/promote
wait_for "$second/api/system" processId
again=$(place "$second")
[[ "$answer" == "$again" ]] || { echo "The new machine answered differently: $answer / $again" >&2; exit 1; }
echo "The standby took over with the guest's session and order: $again"
