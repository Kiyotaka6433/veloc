#!/usr/bin/env bash
# E4: does admission, and the learned model, carry over to a different kind of cache?
# Twitter's cluster52 (Twemcache, small key-value objects) against the Wikimedia images.
#
#   bash bench/twitter_e4.sh      # about 30 minutes on a laptop
#
# Needs data/twitter-c52.gz, made by bench/twitter_to_tsv.py from the start of
# cluster52.sort.zst (see docs/results.md section 7 and the converter's own notes). Everything is simulated with Redis's
# real memory cost charged (--redis-memory), since these objects are smaller than Redis's
# own per-key bookkeeping.
#
# Same protocol as the Wikimedia benchmark, scaled to the trace: tuning slice = the first
# 5,000,000 reads (model trained on 60 %, settings chosen on the next 20 %); benchmark
# slice = the next 1,500,000, measured warm, after the tuning slice has filled the cache.
# Cache = 5 % of the tuning slice's working set.
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$root"
trace=data/twitter-c52.gz
tune=5000000
bench=1500000
total=$((tune + bench))
out=bench/results/twitter-c52
tools=tools/build/install/tools/bin/tools
classes=(--route-classes ns1,ns2,ns3,ns4,ns5,ns6,ns7,ns8,ns9)
py=.venv/Scripts/python
[ -x "$py" ] || py=.venv/bin/python
export JAVA_OPTS=-Xmx8g PYTHONIOENCODING=utf-8
mkdir -p "$out"
./gradlew -q :tools:installDist

echo "== cache size"
"$tools" replay-plan "$trace" --limit "$tune" "${classes[@]}" --cache 0.05 --redis-memory > "$out/tune-plan.txt"
cache="$(grep '^cache_bytes=' "$out/tune-plan.txt" | cut -d= -f2)"
mean="$(grep '^mean_object_bytes=' "$out/tune-plan.txt" | cut -d= -f2)"
echo "cache_bytes=$cache mean_object_bytes=$mean"

echo "== features"
[ -f data/twitter-tune.csv.gz ] || "$tools" featurize "$trace" --limit "$tune" "${classes[@]}" --cache-bytes "$cache" --out data/twitter-tune.csv.gz
[ -f data/twitter-all.csv.gz ] || "$tools" featurize "$trace" --limit "$total" "${classes[@]}" --cache-bytes "$cache" --out data/twitter-all.csv.gz

echo "== train on Twitter; score with both models"
"$py" ml/train_admission.py --features data/twitter-tune.csv.gz --cache-bytes "$cache" --target hits \
    --out-dir ml/models/twitter-c52-hits | tee "$out/train.txt"
mkdir -p ml/models/wikimedia-on-twitter
"$py" ml/score_features.py --model ml/models/upload-scaled-hits/admission.onnx --zero-types \
    --features data/twitter-tune.csv.gz --out ml/models/wikimedia-on-twitter/scores.f32
"$py" ml/score_features.py --model ml/models/twitter-c52-hits/admission.onnx \
    --features data/twitter-all.csv.gz --out data/twitter-all-twitter-model.f32
"$py" ml/score_features.py --model ml/models/upload-scaled-hits/admission.onnx --zero-types \
    --features data/twitter-all.csv.gz --out data/twitter-all-wikimedia-model.f32

echo "== choose settings on the validation window"
"$tools" evaluate "$trace" --limit "$tune" "${classes[@]}" --cache-bytes "$cache" --redis-memory \
    --scores ml/models/twitter-c52-hits/scores.f32,ml/models/wikimedia-on-twitter/scores.f32 \
    --alphas 0,0.5,1 --thresholds 0.1,0.2,0.3,0.5,0.7,1,1.5,2,3,4,6,8 | tee "$out/evaluate.txt"
echo "done; read the validation picks in $out/evaluate.txt and run the warm benchmark:"
echo "  $tools replay-plan $trace --limit $total ${classes[*]} --warmup $(python -c "print($tune/$total)") --cache-bytes $cache --redis-memory ..."
