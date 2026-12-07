#!/usr/bin/env bash
# Reproduces the published results from nothing but this repository: tunes on the first
# part of the trace, benchmarks four arms against real Redis on the part that follows,
# then runs the prefetching benchmark, and prints both tables.
#
#   bash bench/reproduce.sh            # the published setup: about 2.5 hours
#   QUICK=1 bash bench/reproduce.sh    # a small slice, one run: about 10 minutes. Checks that
#                                      # every step works; its numbers are not the published ones.
#
# Needs JDK 25+, Docker running, Python 3.13 and curl. If data/cache-u-00.gz is missing it
# is downloaded from Wikimedia (about 1.5 GB). If .venv is missing it is created from
# ml/requirements.lock (hashes locked for CPython 3.13 on Windows x64; on another platform
# create .venv yourself from ml/requirements.txt first).
#
# Environment (all optional):
#   TUNE=1000000 BENCH=300000   requests in the tuning slice and in the benchmark slice after it
#   RUNS=3 RATE=500             runs per arm, requests per second
#   SESSIONS=6000               sessions per prefetching run
#   CACHE_FRACTION=0.05         cache size as a share of the benchmark slice's working set
#   THRESHOLD=1 ALPHA=0.75 LEARNED_THRESHOLD=1 LEARNED_ALPHA=0.75
#                               the admission rules. These are the values the tuning step chose
#                               for the published setup. The tuning step runs again here and
#                               writes its table to tuning.txt; if you change the slices or the
#                               cache size, read that table and set these to what it picks.
#   OUT_DIR=bench/results/reproduce   (the published results in bench/results/live and
#                                      bench/results/journeys are not touched)
set -euo pipefail

quick="${QUICK:-}"
tune="${TUNE:-$([ -n "$quick" ] && echo 100000 || echo 1000000)}"
bench="${BENCH:-$([ -n "$quick" ] && echo 30000 || echo 300000)}"
runs="${RUNS:-$([ -n "$quick" ] && echo 1 || echo 3)}"
sessions="${SESSIONS:-$([ -n "$quick" ] && echo 600 || echo 6000)}"
rate="${RATE:-500}"
fraction="${CACHE_FRACTION:-0.05}"
threshold="${THRESHOLD:-1}"
alpha="${ALPHA:-0.75}"
learned_threshold="${LEARNED_THRESHOLD:-1}"
learned_alpha="${LEARNED_ALPHA:-0.75}"

root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$root"
out="${OUT_DIR:-$root/bench/results/reproduce}"
trace="data/cache-u-00.gz"
version="reproduce-hits"
tools="tools/build/install/tools/bin/tools"
size=(--size-scale 0.0625 --max-object 1048576)
mkdir -p "$out" data

step() { echo; echo "==== $*"; }

step "1/8 trace"
if [ ! -f "$trace" ]; then
  bash bench/fetch-trace.sh upload cache-u-00.gz
fi

step "2/8 python environment"
if [ -x .venv/Scripts/python ]; then py=.venv/Scripts/python
elif [ -x .venv/bin/python ]; then py=.venv/bin/python
else
  "${PYTHON:-python}" -m venv .venv
  if [ -x .venv/Scripts/python ]; then py=.venv/Scripts/python; else py=.venv/bin/python; fi
  "$py" -m pip install --require-hashes -r ml/requirements.lock
fi
export PYTHONIOENCODING=utf-8

step "3/8 build"
./gradlew -q :tools:installDist

step "4/8 cache size for the benchmark slice"
JAVA_OPTS=-Xmx3g "$tools" replay-plan "$trace" --skip "$tune" --limit "$bench" "${size[@]}" --cache "$fraction" \
    > "$out/cache-size.txt"
cache_bytes="$(grep '^cache_bytes=' "$out/cache-size.txt" | cut -d= -f2)"
echo "cache_bytes=$cache_bytes"

step "5/8 features for both slices"
JAVA_OPTS=-Xmx3g "$tools" featurize "$trace" --limit "$tune" "${size[@]}" --cache-bytes "$cache_bytes" \
    --out data/features-reproduce-tune.csv.gz
JAVA_OPTS=-Xmx3g "$tools" featurize "$trace" --skip "$tune" --limit "$bench" "${size[@]}" --cache-bytes "$cache_bytes" \
    --out data/features-reproduce-bench.csv.gz

step "6/8 train on the tuning slice, tune thresholds on its validation window, score the benchmark slice"
"$py" ml/train_admission.py --features data/features-reproduce-tune.csv.gz --cache-bytes "$cache_bytes" \
    --target hits --out-dir "ml/models/$version"
JAVA_OPTS=-Xmx3g "$tools" evaluate "$trace" --limit "$tune" "${size[@]}" --cache-bytes "$cache_bytes" \
    --scores "ml/models/$version/scores.f32" --alphas 0,0.25,0.5,0.75,1 \
    --thresholds 0.02,0.05,0.1,0.15,0.2,0.3,0.4,0.5,0.7,1,1.5,2,3,4,6,8 > "$out/tuning.txt"
echo "tuning table written to $out/tuning.txt"
"$py" ml/score_features.py --model "ml/models/$version/admission.onnx" \
    --features data/features-reproduce-bench.csv.gz --out data/scores-reproduce-bench.f32

step "7/8 live benchmark: four arms, $runs run(s) each"
SKIP="$tune" CACHE_FRACTION="$fraction" THRESHOLD="$threshold" ALPHA="$alpha" MODEL_VERSION="$version" \
    LEARNED_THRESHOLD="$learned_threshold" LEARNED_ALPHA="$learned_alpha" SCORES=data/scores-reproduce-bench.f32 \
    OUT_DIR="$out/live" bash bench/run-benchmark.sh "$trace" "$bench" "$rate" "$runs"

step "8/8 prefetching benchmark: $sessions sessions, $runs run(s) per mode"
OUT_DIR="$out/journeys" bash bench/run-journeys.sh "$sessions" 40 "$runs"

{
  echo "## Live benchmark"
  echo
  "$py" bench/summarize.py "$out/live" --svg "$out/live-benchmark.svg"
  echo
  echo "## Prefetching"
  echo
  "$py" bench/summarize_journeys.py "$out/journeys"
} > "$out/summary.md"

step "done"
cat "$out/summary.md"
echo
echo "Everything is in $out. Compare with docs/results.md."
