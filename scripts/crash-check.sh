#!/usr/bin/env bash
# Joins, places an order, crashes the exchange and checks that Docker brought it back with the order intact.
set -euo pipefail
base=${1:-http://localhost:8080}
jar=$(mktemp)
key=11111111-2222-4333-8444-555555555555
order='{"symbol":"NIMBLO","side":"BUY","type":"LIMIT","price":10000,"quantity":3}'

ready() { for _ in $(seq 1 120); do curl -sf "$base/api/system" && return; sleep 0.5; done; echo "not ready" >&2; exit 1; }
place() { curl -sf -b "$jar" -H "Idempotency-Key: $key" -H 'Content-Type: application/json' -d "$order" "$base/api/orders"; }
process() { grep -o '"processId":"[^"]*"'; }

before=$(ready | process)
curl -sf -c "$jar" -X POST "$base/api/session" >/dev/null
first=$(place)
curl -sf -b "$jar" -X POST "$base/api/crash"
for _ in $(seq 1 120); do
  after=$(curl -sf "$base/api/system" | process || true)
  [[ -n "$after" && "$after" != "$before" ]] && break
  sleep 0.5
done
[[ -n "$after" && "$after" != "$before" ]] || { echo "The server did not restart" >&2; exit 1; }
second=$(place)
[[ "$first" == "$second" ]] || { echo "The retry got a different answer: $first / $second" >&2; exit 1; }
echo "Restarted as a new process, and the retried order got its original answer: $second"
