#!/usr/bin/env bash
# The shipped settings on four kinds of traffic they were never tuned or trained on (docs/results.md, section 9).
#
#   .venv/bin/pip install zstandard   (.venv/Scripts/pip on Windows)
#   bash bench/unseen.sh      # downloads the start of each trace, then about 15 minutes on a laptop
#
# Nothing is fitted here: frequency rule with alpha 1 and threshold 1.5, the Wikimedia model with
# alpha 0.75 and threshold 1.5. Of 3,000,000 requests the first two thirds only fill the cache and
# the last third is measured. Simulated, with Redis's real memory cost charged.
set -euo pipefail
cd "$(dirname "$0")/.."
base=https://cache-datasets.s3.amazonaws.com/cache_dataset_oracleGeneral
py=.venv/Scripts/python; [ -x "$py" ] || py=.venv/bin/python
tools=tools/build/install/tools/bin/tools
export JAVA_OPTS=-Xmx2500m PYTHONIOENCODING=utf-8
data=data/unseen; out=bench/results/unseen
mkdir -p "$data" "$out"
./gradlew -q :tools:installDist

while read -r name path; do
  [ -f "$data/$name.gz" ] || { curl -s "$base/$path" || true; } | "$py" bench/libcachesim_to_tsv.py "$data/$name.gz" 3000000
  for share in 0.05 0.01; do
    run="$data/$name-$share"; opts=(--max-object 2000000000 --redis-memory)
    "$tools" replay-plan "$data/$name.gz" "${opts[@]}" --cache "$share" --warmup 0.6667 > "$run.plan"
    cache="$(grep '^cache_bytes=' "$run.plan" | cut -d= -f2)"
    "$tools" featurize "$data/$name.gz" "${opts[@]}" --cache-bytes "$cache" --out "$run.csv.gz" > /dev/null
    "$py" ml/score_features.py --model ml/models/upload-scaled-hits/admission.onnx --zero-types \
        --features "$run.csv.gz" --out "$run.f32" > /dev/null
    "$tools" replay-plan "$data/$name.gz" "${opts[@]}" --cache-bytes "$cache" --warmup 0.6667 \
        --alpha 1 --threshold 1.5 --scores "$run.f32" --learned-alpha 0.75 --learned-threshold 1.5 \
        --adaptive > "$out/$name-$share.txt"
    echo "$name $share: $(grep -E '^sim_(lru|lfu|velo|learned)_object_hit' "$out/$name-$share.txt" | tr '\n' ' ')"
  done
done <<'TRACES'
tencent-photo 2018_tencentPhoto/tencent_photo1.oracleGeneral.zst
meta-kv 2022_metaKV/meta_kvcache_traces_1.oracleGeneral.bin.zst
cloudphysics-w105 2015_cloudphysics/w105.oracleGeneral.bin.zst
meta-cdn 2022_metaCDN/meta_reag.oracleGeneral.zst
TRACES
