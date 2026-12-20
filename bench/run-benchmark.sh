#!/usr/bin/env bash
# Replays a trace slice through the proxy once per arm against real Redis, and writes
# the simulator's prediction next to the measured result.
#
#   bench/run-benchmark.sh data/cache-u-00.gz [limit=300000] [rate=500] [runs=1]
#
# Environment (all optional):
#   SIZE_SCALE=0.0625      every object size is multiplied by this so the cache fits a laptop
#   CACHE_FRACTION=0.01    cache size as a share of the (scaled) working set
#   THRESHOLD=3 ALPHA=0.5  the velo arm's size-weighted sketch rule
#   SKIP=0                 requests to drop from the start of the trace before the slice
#   MODEL_VERSION=         a directory under ml/models; setting it adds a fourth arm, "learned"
#   LEARNED_THRESHOLD=0.3 LEARNED_ALPHA=0   the learned arm's rule
#   SCORES=                model scores for the slice (ml/score_features.py), for its prediction
#   ORIGIN_LATENCY_MS=20   fixed wait the origin adds to every request
#   MAX_OBJECT=1048576     scaled sizes above this are cut to it, in the simulator and live alike
#   ADAPTIVE=              1 adds an arm, "adaptive": the velo arm's rule, used only while it beats
#                          storing everything
#   REDIS_MEMORY=          1 makes the prediction charge Redis's bookkeeping per key
#   ARMS=                  only these arms, e.g. ARMS=learned (default: all)
#   WARMUP=0.2             share of the slice replayed before measuring starts
#   CACHE_BYTES=           a fixed cache size in bytes instead of CACHE_FRACTION
#                          (the warm run: SKIP=0, limit 1300000, WARMUP=0.76923077 and
#                          CACHE_BYTES=33560079 measure the usual 300,000-request benchmark
#                          slice after 1,000,000 requests have filled the cache)
#   OUT_DIR=bench/results/live
#
# Needs Docker running. For each arm: empty its Redis, start a fresh proxy (so no request
# history carries over), replay, record Redis and proxy counters, stop the proxy.
# The learned and adaptive arms run against the velo arm's Redis, which is emptied before every run.
set -euo pipefail

trace="${1:?usage: run-benchmark.sh <trace.gz> [limit] [rate] [runs]}"
limit="${2:-300000}"
rate="${3:-500}"
runs="${4:-1}"
scale="${SIZE_SCALE:-0.0625}"
fraction="${CACHE_FRACTION:-0.01}"
threshold="${THRESHOLD:-3}"
alpha="${ALPHA:-0.5}"
latency="${ORIGIN_LATENCY_MS:-20}"
max_object="${MAX_OBJECT:-1048576}"
skip="${SKIP:-0}"
model="${MODEL_VERSION:-}"
learned_threshold="${LEARNED_THRESHOLD:-0.3}"
learned_alpha="${LEARNED_ALPHA:-0}"
warmup="${WARMUP:-0.2}"
slice=(--skip "$skip" --limit "$limit" --size-scale "$scale" --max-object "$max_object" --warmup "$warmup")
cache_size=(--cache "$fraction")
[ -n "${REDIS_MEMORY:-}" ] && slice+=(--redis-memory)
plan_extra=()
[ -n "${ADAPTIVE:-}" ] && plan_extra=(--adaptive)
[ -n "${CACHE_BYTES:-}" ] && cache_size=(--cache-bytes "$CACHE_BYTES")

root="$(cd "$(dirname "$0")/.." && pwd)"
out="${OUT_DIR:-$root/bench/results/live}"
compose=(docker compose -f "$root/deploy/docker-compose.yml")
tools="$root/tools/build/install/tools/bin/tools"
mkdir -p "$out"

cd "$root"
./gradlew -q :tools:installDist :proxy:bootJar :origin-api:bootJar
proxy_jar="$(ls proxy/build/libs/proxy-*.jar | grep -v plain)"
origin_jar="$(ls origin-api/build/libs/origin-api-*.jar | grep -v plain)"

echo "== simulator prediction"
plan_learned=()
if [ -n "${SCORES:-}" ]; then
  plan_learned=(--scores "$SCORES" --learned-threshold "$learned_threshold" --learned-alpha "$learned_alpha")
fi
JAVA_OPTS=-Xmx3g "$tools" replay-plan "$trace" "${slice[@]}" "${cache_size[@]}" \
    --threshold "$threshold" --alpha "$alpha" "${plan_learned[@]}" "${plan_extra[@]}" | tee "$out/plan.txt"
value() { grep "^$1=" "$out/plan.txt" | cut -d= -f2; }
cache_bytes="$(value cache_bytes)"
mean_bytes="$(value mean_object_bytes)"
# Redis counts its own bookkeeping against maxmemory: about 1 MB when empty, plus roughly
# 150 bytes per key, which is not added here and makes the live cache slightly smaller
# than the simulated one.
redis_bytes=$((cache_bytes + 1048576))

echo "== redis arms, maxmemory $redis_bytes bytes each"
CACHE_BYTES="$redis_bytes" "${compose[@]}" up -d --force-recreate --wait redis-lru redis-lfu redis-velo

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
origin_pid=$!
pids+=("$origin_pid")
wait_for http://127.0.0.1:8081/actuator/health
# A just-started JVM is slow until its hot code is compiled; do not let the first arm pay for that.
for i in $(seq 1 300); do
  curl -s --max-time 5 -o /dev/null "http://127.0.0.1:8081/obj/warm$i?size=20000" || true
done

arms=(lru lfu velo)
proxy_learned=()
if [ -n "$model" ]; then
  arms+=(learned)
  proxy_learned=(--velocache.model-version="$model"
      --velocache.arms.learned.redis-uri=redis://127.0.0.1:6381 --velocache.arms.learned.policy=learned
      --velocache.arms.learned.threshold="$learned_threshold" --velocache.arms.learned.alpha="$learned_alpha")
fi

proxy_adaptive=()
if [ -n "${ADAPTIVE:-}" ]; then
  arms+=(adaptive)
  proxy_adaptive=(--velocache.arms.adaptive.redis-uri=redis://127.0.0.1:6381 --velocache.arms.adaptive.policy=sketch
      --velocache.arms.adaptive.threshold="$threshold" --velocache.arms.adaptive.alpha="$alpha"
      --velocache.arms.adaptive.adaptive=true)
fi

if [ -n "${ARMS:-}" ]; then
  read -r -a arms <<< "$ARMS"
fi

for run in $(seq 1 "$runs"); do
  for arm in "${arms[@]}"; do
    name="$arm-run$run"
    redis="redis-$arm"
    case "$arm" in learned | adaptive) redis=redis-velo ;; esac
    echo "== $name"
    "${compose[@]}" exec -T "$redis" redis-cli flushall > /dev/null
    "${compose[@]}" exec -T "$redis" redis-cli config resetstat > /dev/null

    java -Xmx512m --enable-native-access=ALL-UNNAMED -jar "$proxy_jar" \
        --velocache.cache-bytes="$cache_bytes" --velocache.mean-object-bytes="$mean_bytes" \
        --velocache.ttl=6h --velocache.redis-connections=8 --velocache.arms.velo.threshold="$threshold" --velocache.arms.velo.alpha="$alpha" \
        "${proxy_learned[@]}" "${proxy_adaptive[@]}" > "$out/$name.proxy.log" 2>&1 &
    proxy_pid=$!
    pids+=("$proxy_pid")
    wait_for http://127.0.0.1:8080/actuator/health

    JAVA_OPTS=-Xmx3g "$tools" replay "$trace" "${slice[@]}" --arm "$arm" \
        --rate "$rate" --out "$out/$name.json"

    {
      "${compose[@]}" exec -T "$redis" redis-cli info stats | grep -E "^(evicted_keys|keyspace_hits|keyspace_misses|total_commands_processed):"
      "${compose[@]}" exec -T "$redis" redis-cli info memory | grep -E "^(used_memory|maxmemory):"
      echo "dbsize:$("${compose[@]}" exec -T "$redis" redis-cli dbsize)"
    } | tr -d '\r' > "$out/$name.redis.txt"
    curl -s --max-time 5 http://127.0.0.1:8080/admin/stats > "$out/$name.proxy.json"

    kill "$proxy_pid" 2>/dev/null || true
    wait "$proxy_pid" 2>/dev/null || true
  done
done

echo "== done; results in $out"
