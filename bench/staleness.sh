#!/usr/bin/env bash
# How well does an admission model trained earlier hold up on later traffic?
#
#   bash bench/staleness.sh <label> <trace.gz> <skip>
#
# The test slice is the 300,000 requests after <skip> in <trace.gz>. Three policies are
# simulated on it, all at the same cache size and with the same rule (alpha, threshold):
#
#   sketch       the size-weighted frequency rule, which has no model to go stale
#   old model    OLD_MODEL (default: upload-scaled-hits, trained on the first 600,000
#                requests of day 0)
#   fresh model  trained here on the 1,000,000 requests just before the test slice
#
# "old model" minus "fresh model" is what staleness costs; "old model" minus "sketch" is
# whether a stale model is still worth having. Simulator only: no Redis, no proxy.
#
# Environment (all optional):
#   CACHE_BYTES=33560079   the cache size the old model was trained for
#   THRESHOLD=1 ALPHA=0.75 the rule, as tuned at the start of day 0. It is deliberately
#                          not retuned for the fresh model, so the comparison isolates
#                          the model; a retuned fresh model could only do better.
#   OLD_MODEL=upload-scaled-hits
#   ROUTE_CLASSES=...      content types in the order the old model's training data numbered them
#   OUT_DIR=bench/results/staleness
set -euo pipefail

label="${1:?usage: staleness.sh <label> <trace.gz> <skip>}"
trace="${2:?trace file}"
skip="${3:?requests to skip before the test slice}"
bench=300000
tune=1000000
cache_bytes="${CACHE_BYTES:-33560079}"
threshold="${THRESHOLD:-1}"
alpha="${ALPHA:-0.75}"
old_model="${OLD_MODEL:-upload-scaled-hits}"

root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$root"
out="${OUT_DIR:-$root/bench/results/staleness}"
tools="tools/build/install/tools/bin/tools"
# Content types are numbered in one fixed order (the proxy's velocache.route-classes), so
# that a model trained on one day's file reads another day's file correctly.
size=(--size-scale 0.0625 --max-object 1048576
    --route-classes "${ROUTE_CLASSES:-png,jpeg,gif,x-icon,svg+xml,tiff,vnd.djvu,webp,x-xcf}")
if [ -x .venv/Scripts/python ]; then py=.venv/Scripts/python; else py=.venv/bin/python; fi
export PYTHONIOENCODING=utf-8 JAVA_OPTS=-Xmx3g
mkdir -p "$out" data

if [ "$skip" -lt "$tune" ]; then
  echo "skip must be at least $tune so a fresh model has data to train on" >&2
  exit 2
fi

./gradlew -q :tools:installDist

echo "== $label: features for the test slice"
"$tools" featurize "$trace" --skip "$skip" --limit "$bench" "${size[@]}" --cache-bytes "$cache_bytes" \
    --out "data/stale-$label-test.csv.gz" > /dev/null

echo "== $label: old model ($old_model)"
"$py" ml/score_features.py --model "ml/models/$old_model/admission.onnx" \
    --features "data/stale-$label-test.csv.gz" --out "data/stale-$label-old.f32" > /dev/null

echo "== $label: fresh model, trained on the $tune requests before the slice"
"$tools" featurize "$trace" --skip "$((skip - tune))" --limit "$tune" "${size[@]}" --cache-bytes "$cache_bytes" \
    --out "data/stale-$label-tune.csv.gz" > /dev/null
"$py" ml/train_admission.py --features "data/stale-$label-tune.csv.gz" --cache-bytes "$cache_bytes" \
    --target hits --out-dir "ml/models/stale-$label" > "$out/$label-train.txt"
"$py" ml/score_features.py --model "ml/models/stale-$label/admission.onnx" \
    --features "data/stale-$label-test.csv.gz" --out "data/stale-$label-new.f32" > /dev/null

for which in old new; do
  "$tools" replay-plan "$trace" --skip "$skip" --limit "$bench" "${size[@]}" --cache-bytes "$cache_bytes" \
      --threshold "$threshold" --alpha "$alpha" --scores "data/stale-$label-$which.f32" \
      --learned-threshold "$threshold" --learned-alpha "$alpha" > "$out/$label-$which.txt"
done

value() { grep "^$2=" "$out/$label-$1.txt" | cut -d= -f2; }
echo "== $label (skip $skip): object hit ratio"
echo "   lru          $(value old sim_lru_object_hit)"
echo "   sketch       $(value old sim_velo_object_hit)"
echo "   old model    $(value old sim_learned_object_hit)"
echo "   fresh model  $(value new sim_learned_object_hit)"
