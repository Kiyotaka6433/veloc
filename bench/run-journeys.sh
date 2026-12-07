#!/usr/bin/env bash
# Plays synthetic shop sessions through the proxy with prefetching off and on, against
# real Redis, and records latency per journey step and what prefetching cost the origin.
#
#   bench/run-journeys.sh [sessions=6000] [sessions_per_second=40] [runs=3]
#
# Environment (all optional):
#   THINK_MS=300           pause between a session's requests (varies from half to 1.5 times this)
#   ORIGIN_LATENCY_MS=20   fixed wait the origin adds to every request
#   MODEL=deploy/journeys.txt   journey model, written by `tools journey-train`
#   OUT_DIR=bench/results/journeys
#
# Needs Docker running. Both modes of a run replay the same sessions; each starts from an
# empty Redis and a freshly started proxy. Every miss is stored (policy "always"), so the
# only difference between the modes is prefetching.
set -euo pipefail

sessions="${1:-6000}"
rate="${2:-40}"
runs="${3:-3}"
think="${THINK_MS:-300}"
latency="${ORIGIN_LATENCY_MS:-20}"

root="$(cd "$(dirname "$0")/.." && pwd)"
model="${MODEL:-$root/deploy/journeys.txt}"
out="${OUT_DIR:-$root/bench/results/journeys}"
compose=(docker compose -f "$root/deploy/docker-compose.yml")
tools="$root/tools/build/install/tools/bin/tools"
mkdir -p "$out"

cd "$root"
./gradlew -q :tools:installDist :proxy:bootJar :origin-api:bootJar
proxy_jar="$(ls proxy/build/libs/proxy-*.jar | grep -v plain)"
origin_jar="$(ls origin-api/build/libs/origin-api-*.jar | grep -v plain)"

CACHE_BYTES=67108864 "${compose[@]}" up -d --force-recreate --wait redis-lru

pids=()
cleanup() { for pid in "${pids[@]:-}"; do kill "$pid" 2>/dev/null || true; done; }
trap cleanup EXIT

wait_for() {
  for _ in $(seq 1 90); do
    curl -sf --max-time 2 -o /dev/null "$1" && return 0
    sleep 1
  done
  echo "timed out waiting for $1" >&2
  return 1
}

java -Xmx384m -jar "$origin_jar" --origin.latency-ms="$latency" > "$out/origin.log" 2>&1 &
pids+=("$!")
wait_for http://127.0.0.1:8081/actuator/health
for i in $(seq 1 300); do
  curl -s --max-time 5 -o /dev/null "http://127.0.0.1:8081/users/$i/orders" || true
done
origin_reads() { curl -s --max-time 5 http://127.0.0.1:8081/admin/journey-stats | tr -dc '0-9'; }

for run in $(seq 1 "$runs"); do
  for mode in off on; do
    name="prefetch-$mode-run$run"
    echo "== $name"
    "${compose[@]}" exec -T redis-lru redis-cli flushall > /dev/null

    java -Xmx512m --enable-native-access=ALL-UNNAMED -jar "$proxy_jar" \
        --velocache.default-arm=lru --velocache.redis-connections=8 --velocache.prefetch.model="$model" \
        --velocache.arms.lru.prefetch="$([ "$mode" = on ] && echo true || echo false)" \
        > "$out/$name.proxy.log" 2>&1 &
    proxy_pid=$!
    pids+=("$proxy_pid")
    wait_for http://127.0.0.1:8080/actuator/health

    before="$(origin_reads)"
    "$tools" journey --arm lru --sessions "$sessions" --rate "$rate" --think-ms "$think" --seed "$((100 + run))" \
        --out "$out/$name.json" > /dev/null
    echo "origin_reads=$(( $(origin_reads) - before ))" > "$out/$name.origin.txt"
    curl -s --max-time 5 http://127.0.0.1:8080/admin/stats > "$out/$name.proxy.json"

    kill "$proxy_pid" 2>/dev/null || true
    wait "$proxy_pid" 2>/dev/null || true
  done
done

echo "== done; results in $out"
