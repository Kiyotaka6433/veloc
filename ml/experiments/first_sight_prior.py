"""Prototype: does an online, causal "how often do first sights of this kind come back"
feature help the admission model?

For each request, bucket = (content type, floor(log2 scaled size)). Two decayed counters
per bucket: first sights, and first sights that got a second request within H requests
(counted only when that second request arrives, so the feature never sees the future).
Feature = (returns + 1) / (first sights + 2), read before the current request is counted.
A second, global version ignores the bucket.

Writes scores for the 1,000,000-row tuning CSV (for `tools evaluate`) and the 1,300,000-row
CSV (for the warm benchmark-slice replay). Result: no gain; see docs/results.md section 6.

Run from the repository root, after
`tools featurize data/cache-u-00.gz --limit 1300000 --size-scale 0.0625 --max-object 1048576
--cache-bytes 33560079 --out data/exp-1300k.csv.gz`:

    python ml/experiments/first_sight_prior.py
"""
import sys
import gzip
import math

import lightgbm as lgb
import numpy as np
import pandas as pd

sys.path.insert(0, "ml")
from train_admission import FEATURES  # noqa: E402

H = 153_152          # the future_hits horizon printed by featurize
HALF_LIFE = 200_000  # requests
N = 1_300_000


def priors(n):
    # Same rows as the Java reader: it skips malformed lines and zero-byte responses.
    raw = pd.read_csv("data/cache-u-00.gz", sep="\t", nrows=int(n * 1.05), usecols=[1, 2, 3],
                      names=["key", "type", "size"], header=0, dtype=str)
    raw["key"] = pd.to_numeric(raw["key"], errors="coerce")
    raw["size"] = pd.to_numeric(raw["size"], errors="coerce")
    raw = raw[raw["key"].notna() & raw["type"].notna() & (raw["size"] > 0)].head(n)
    raw = raw.astype({"key": np.int64, "size": np.int64})
    assert len(raw) == n
    keys = raw["key"].to_numpy()
    types = raw["type"].astype("category").cat.codes.to_numpy()
    sizes = np.minimum(np.maximum(np.floor(raw["size"].to_numpy() * 0.0625 + 0.5).astype(np.int64), 1), 1_048_576)
    buckets = types.astype(np.int64) * 64 + np.floor(np.log2(sizes)).astype(np.int64)
    decay = 0.5 ** (1 / HALF_LIFE)
    first_seen = {}       # key -> (time of first sight, bucket) until its second sight
    seen = set()
    F = {}; R = {}; stamp = {}
    gF = gR = 0.0; gstamp = 0
    out_b = np.empty(n, np.float32); out_g = np.empty(n, np.float32)

    def get(d, b, t):
        v = d.get(b, 0.0)
        return v * decay ** (t - stamp.get(b, t))

    for t in range(n):
        k = int(keys[t]); b = int(buckets[t])
        # read features first
        f = get(F, b, t); r = get(R, b, t)
        out_b[t] = (r + 1) / (f + 2)
        g = decay ** (t - gstamp)
        out_g[t] = (gR * g + 1) / (gF * g + 2)
        if k not in seen:
            seen.add(k)
            first_seen[k] = (t, b)
            F[b] = f + 1; R[b] = r; stamp[b] = t
            gF = gF * g + 1; gR *= g; gstamp = t
        elif k in first_seen:
            t0, b0 = first_seen.pop(k)
            if t - t0 <= H:
                f0 = get(F, b0, t); r0 = get(R, b0, t)
                F[b0] = f0; R[b0] = r0 + 1; stamp[b0] = t
                gF *= g; gR = gR * g + 1; gstamp = t
    return sizes, out_b, out_g


sizes, prior_b, prior_g = priors(N)
params = dict(objective="poisson", n_estimators=200, max_depth=6, num_leaves=63, learning_rate=0.1,
              subsample=0.8, subsample_freq=1, colsample_bytree=0.9, min_child_samples=200, verbose=-1)
cols = FEATURES + ["prior_bucket", "prior_global"]


def frame(path, rows):
    f = pd.read_csv(path, usecols=FEATURES + ["seq", "size", "future_hits"], dtype=np.float32)
    seq = f["seq"].to_numpy().astype(np.int64)
    assert (seq == np.arange(len(f))).all()
    mismatch = int((f["size"].to_numpy().astype(np.int64) != sizes[: len(f)]).sum())
    print(f"{path}: {len(f):,} rows, size mismatches (all rows): {mismatch}")
    assert mismatch == 0, "CSV rows do not line up with trace rows"
    f["prior_bucket"] = prior_b[: len(f)]
    f["prior_global"] = prior_g[: len(f)]
    return f


tune = frame("data/features-upload-scaled-tune.csv.gz", 1_000_000)
warm = frame("data/exp-1300k.csv.gz", N)
n = len(tune); tr, va = int(n * 0.6), int(n * 0.8)
for name, use in (("exp-prior", cols), ("exp-prior-bucket", FEATURES + ["prior_bucket"])):
    x = tune[use].to_numpy(np.float32); y = tune["future_hits"].to_numpy(np.float32)
    m = lgb.LGBMRegressor(**params)
    m.fit(x[:tr], y[:tr], eval_set=[(x[tr:va], y[tr:va])], eval_metric="poisson",
          callbacks=[lgb.early_stopping(30, verbose=False)])
    gain = dict(zip(use, m.booster_.feature_importance(importance_type="gain")))
    total = sum(gain.values())
    print(name, "trees", m.booster_.num_trees(), "gain %:",
          {k: round(100 * v / total, 2) for k, v in gain.items() if v / total > 0.004})
    m.predict(x).astype("<f4").tofile(f"data/{name}-tune.f32")
    m.predict(warm[use].to_numpy(np.float32)).astype("<f4").tofile(f"data/{name}-1300k.f32")
print("done")
