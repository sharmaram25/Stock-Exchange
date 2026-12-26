#!/usr/bin/env bash
# Takes the leader away in three ways and checks that a guest's order and session are still there.
# Needs: docker compose -f compose.cluster.yaml --profile monitoring up --build --detach
set -euo pipefail
base=http://localhost:8080
compose="docker compose -f compose.cluster.yaml"
jar=$(mktemp)
order='{"symbol":"NIMBLO","side":"BUY","type":"LIMIT","price":10000,"quantity":3}'

fail() { echo "$1" >&2; exit 1; }
wait_for() { for _ in $(seq 1 240); do curl -sf -m 2 "$1" | grep -q "$2" && return; sleep 0.5; done; fail "$1 never said $2"; }
status() { curl -sf -m 5 "$base/api/system"; }
leader() { for _ in $(seq 1 100); do curl -sf -m 5 "$base/api/leader" && return; sleep 0.2; done; fail "There is no leader"; }
# The same key every time, so this places one order and afterwards only asks what became of it.
place() { curl -s -m 10 --retry 20 --retry-delay 1 --retry-all-errors --fail -b "$jar" -d "$order" \
  -H 'Idempotency-Key: 22222222-2222-4333-8444-555555555555' -H 'Content-Type: application/json' "$base/api/orders"; }
same() { local again; again=$(place); [[ "$again" == "$answer" ]] || fail "$1: the answer changed from $answer to $again"; }
complete() { for _ in $(seq 1 240); do [[ $(status | grep -o '"reachable":true' | wc -l) == 2 ]] && return; sleep 0.5; done; fail "A machine is missing: $(status)"; }

wait_for "$base/api/system" '"leads":true'
complete
curl -sf -c "$jar" -X POST "$base/api/session" >/dev/null
answer=$(place)
echo "Machine $(leader) leads and answered: $answer"

first=$(leader)
curl -sf -b "$jar" -X POST "$base/api/crash"
killed=$(date +%s%3N)
while [[ "$(curl -sf -m 5 "$base/api/leader" || true)" == "$first" ]]; do sleep 0.02; done
same "After a crash"
echo "Machine $first was killed. $(($(date +%s%3N) - killed)) ms later machine $(leader) gave the same answer"
complete

# A frozen machine is worse than a dead one: when it wakes up it still believes that it leads.
second=$(leader)
$compose pause "machine$second" 2>/dev/null
for _ in $(seq 1 100); do [[ "$(curl -sf -m 5 "$base/api/leader" || true)" =~ ^[^$second]$ ]] && break; sleep 0.1; done
same "With a frozen leader"
id=$(grep -o '"orderId":[0-9]*' <<<"$answer" | grep -o '[0-9]*')
curl -sf -m 10 -b "$jar" -X DELETE -H 'Idempotency-Key: 33333333-2222-4333-8444-555555555555' "$base/api/orders/$id" >/dev/null
echo "Machine $second was frozen, and machine $(leader) took over and cancelled the order"
$compose unpause "machine$second" 2>/dev/null
complete
[[ "$(leader)" != "$second" ]] || echo "Machine $second was elected again, which is allowed"
curl -sf -m 10 -b "$jar" -X DELETE -H 'Idempotency-Key: 44444444-2222-4333-8444-555555555555' "$base/api/orders/$id" >/dev/null \
  && fail "The cancelled order came back"

$compose kill machine1 machine2 machine3 2>/dev/null
$compose up --detach 2>/dev/null
wait_for "$base/api/system" '"leads":true'
same "After killing all three"
echo "All three were killed, and machine $(leader) still gives the same answer"

wait_for http://localhost:3000/api/dashboards/uid/exchange 'Replay Exchange'
wait_for 'http://localhost:3000/api/datasources/proxy/uid/prometheus/api/v1/query?query=count(exchange_leads)' '"3"'
echo "Grafana shows all three machines"
