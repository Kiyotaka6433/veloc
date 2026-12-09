#!/usr/bin/env bash
# Starts everything the dashboard needs, sends generated traffic to all three arms at
# once, and stops again when the traffic ends.
#
#   bash bench/run-demo.sh [scan|flash] [seconds=180]
#
# Then open http://127.0.0.1:8080/admin/dashboard while it runs.
#
#   scan   normal traffic, then a crawler requesting thousands of objects once each on top
#          of it, then normal traffic again
#   flash  normal traffic, then the popular objects are replaced by ones never seen before
#
# The cache is deliberately small (8 MB per arm, roughly a fifth of the popular objects),
# so that what is stored matters. This is a demonstration; no published number comes
# from it. Needs Docker running.
set -euo pipefail

scenario="${1:-scan}"
seconds="${2:-180}"
cache_bytes=8388608
mean_bytes=9000

root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$root"
compose=(docker compose -f "$root/deploy/docker-compose.yml")
logs="$root/build/demo"
mkdir -p "$logs"

./gradlew -q :tools:installDist :proxy:bootJar :origin-api:bootJar
proxy_jar="$(ls proxy/build/libs/proxy-*.jar | grep -v plain)"
origin_jar="$(ls origin-api/build/libs/origin-api-*.jar | grep -v plain)"

CACHE_BYTES=$((cache_bytes + 1048576)) "${compose[@]}" up -d --force-recreate --wait redis-lru redis-lfu redis-velo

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

java -Xmx384m -jar "$origin_jar" > "$logs/origin.log" 2>&1 &
pids+=("$!")
java -Xmx512m --enable-native-access=ALL-UNNAMED -jar "$proxy_jar" \
    --velocache.cache-bytes="$cache_bytes" --velocache.mean-object-bytes="$mean_bytes" \
    --velocache.redis-connections=8 --velocache.arms.velo.threshold=2 --velocache.arms.velo.alpha=0.75 \
    > "$logs/proxy.log" 2>&1 &
pids+=("$!")
wait_for http://127.0.0.1:8081/actuator/health
wait_for http://127.0.0.1:8080/actuator/health

echo
echo "Open http://127.0.0.1:8080/admin/dashboard"
echo
tools/build/install/tools/bin/tools demo "$scenario" --seconds "$seconds"
