"""Train the admission model and export it to ONNX.

Input is the file written by `tools featurize`. A row is positive when the object comes
back before `beta * cache_bytes` of other distinct objects have gone by, i.e. when storing
it would have paid off.

    python ml/train_admission.py --features data/features-text-day00-c01.csv.gz \
        --cache-bytes 652343047 --out-dir ml/models/text-day00-c01
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path

import lightgbm as lgb
import numpy as np
import onnxruntime as ort
import pandas as pd
from onnxmltools import convert_lightgbm
from onnxmltools.convert.common.data_types import FloatTensorType
from sklearn.metrics import average_precision_score, roc_auc_score

# Order is the contract with AdmissionContext.toFeatures in the Java core.
FEATURES = [
    "cms_freq",
    "decayed_freq",
    "delta1",
    "delta2",
    "delta3",
    "log2_size",
    "seen_before",
    # Content type, one 0/1 column per type (AdmissionContext.ROUTE_CLASS_SLOTS).
    *(f"type_{i}" for i in range(1, 10)),
]


def load(path: Path, cache_bytes: int, beta: float, target: str = "reuse") -> tuple[np.ndarray, np.ndarray]:
    column = "fwd_distance" if target == "reuse" else "future_hits"
    dtypes = {name: "float32" for name in FEATURES} | {column: "int64"}
    frame = pd.read_csv(path, usecols=FEATURES + [column], dtype=dtypes)
    values = frame[column].to_numpy()
    if target == "reuse":
        labels = ((values >= 0) & (values <= beta * cache_bytes)).astype(np.int8)
    else:
        labels = values.astype(np.float32)
    return frame[FEATURES].to_numpy(dtype=np.float32), labels


def score(model, xs: np.ndarray, hits: bool) -> np.ndarray:
    """The number the admission threshold is applied to."""
    return model.predict(xs) if hits else model.predict_proba(xs)[:, 1]


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--features", type=Path, required=True)
    parser.add_argument("--cache-bytes", type=int, required=True, help="printed by `tools featurize`")
    parser.add_argument("--beta", type=float, default=1.0, help="label boundary as a multiple of the cache size")
    parser.add_argument("--out-dir", type=Path, required=True)
    parser.add_argument(
        "--target",
        choices=["reuse", "hits"],
        default="reuse",
        help="reuse: probability the object returns within the boundary; "
        "hits: expected number of further requests within the sketch window",
    )
    parser.add_argument("--trees", type=int, default=200)
    parser.add_argument("--depth", type=int, default=6)
    parser.add_argument(
        "--monotone",
        action="store_true",
        help="force the score never to fall as cms_freq or decayed_freq rises",
    )
    parser.add_argument(
        "--weight-alpha",
        type=float,
        default=0.0,
        help="weight each row by (mean size / size)^A in training, so the trees spend their "
        "splits where the size-weighted rule decides; 0 weights every row the same",
    )
    args = parser.parse_args()

    x, y = load(args.features, args.cache_bytes, args.beta, args.target)
    hits = args.target == "hits"
    n = len(y)
    # Split by time, never at random: the model must predict the future from the past.
    train_end, val_end = int(n * 0.6), int(n * 0.8)
    x_train, y_train = x[:train_end], y[:train_end]
    weights = None
    if args.weight_alpha:
        sizes = np.exp2(x_train[:, FEATURES.index("log2_size")])
        weights = (sizes.mean() / sizes) ** args.weight_alpha
        weights = (weights / weights.mean()).astype(np.float32)
    x_val, y_val = x[train_end:val_end], y[train_end:val_end]
    x_test, y_test = x[val_end:], y[val_end:]
    print(f"{n:,} rows; label mean: train {y_train.mean():.3f}, val {y_val.mean():.3f}, test {y_test.mean():.3f}")

    model_class = lgb.LGBMRegressor if hits else lgb.LGBMClassifier
    model = model_class(
        objective="poisson" if hits else "binary",
        n_estimators=args.trees,
        max_depth=args.depth,
        num_leaves=min(63, 2**args.depth - 1),
        learning_rate=0.1,
        subsample=0.8,
        subsample_freq=1,
        colsample_bytree=0.9,
        min_child_samples=200,
        monotone_constraints=[1 if args.monotone and name in ("cms_freq", "decayed_freq") else 0 for name in FEATURES],
        verbose=-1,
    )
    model.fit(
        x_train,
        y_train,
        sample_weight=weights,
        eval_set=[(x_val, y_val)],
        # Stop on log-loss, not AUC: AUC is nearly flat from the first tree on this data,
        # which would freeze the model before its probabilities are calibrated.
        eval_metric="poisson" if hits else "binary_logloss",
        callbacks=[lgb.early_stopping(30), lgb.log_evaluation(20)],
    )

    metrics = {}
    for name, xs, ys in (("val", x_val, y_val), ("test", x_test, y_test)):
        p = score(model, xs, hits)
        positive = ys > 0
        metrics[f"{name}_auc"] = float(roc_auc_score(positive, p))
        metrics[f"{name}_average_precision"] = float(average_precision_score(positive, p))
        if hits:
            metrics[f"{name}_mean_abs_error"] = float(np.abs(p - ys).mean())
        # What the second-hit rule alone achieves on the same rows, for comparison.
        seen = xs[:, FEATURES.index("seen_before")] > 0
        metrics[f"{name}_second_hit_precision"] = float(positive[seen].mean()) if seen.any() else 0.0
        metrics[f"{name}_second_hit_recall"] = float(seen[positive].mean()) if positive.any() else 0.0
    for key, value in metrics.items():
        print(f"{key:32s} {value:.4f}")

    args.out_dir.mkdir(parents=True, exist_ok=True)
    onnx_model = convert_lightgbm(
        model,
        initial_types=[("input", FloatTensorType([None, len(FEATURES)]))],
        zipmap=False,  # plain float tensor of probabilities instead of a list of maps
    )
    onnx_path = args.out_dir / "admission.onnx"
    onnx_path.write_bytes(onnx_model.SerializeToString())

    # Golden vectors: the Java scorer must reproduce these probabilities.
    sample = x_test[:: max(1, len(x_test) // 1000)][:1000]
    expected = score(model, sample, hits)
    session = ort.InferenceSession(str(onnx_path), providers=["CPUExecutionProvider"])
    outputs = session.run(None, {"input": sample})
    actual = np.asarray(outputs[0]).reshape(-1) if hits else np.asarray(outputs[1])[:, 1]
    max_diff = float(np.abs(actual - expected).max())
    print(f"ONNX vs LightGBM, max score difference: {max_diff:.2e}")
    if max_diff > (1e-3 if hits else 1e-5):
        raise SystemExit("ONNX export does not match the trained model")
    golden = pd.DataFrame(sample, columns=FEATURES)
    golden["score"] = actual
    golden.to_csv(args.out_dir / "golden.csv", index=False, float_format="%.9g")

    # Probability for every request, as raw little-endian float32, for `tools evaluate`.
    scores = np.concatenate([score(model, x[i : i + 1_000_000], hits) for i in range(0, n, 1_000_000)])
    scores.astype("<f4").tofile(args.out_dir / "scores.f32")

    metadata = {
        "features": FEATURES,
        "cache_bytes": args.cache_bytes,
        "beta": args.beta,
        "rows": n,
        "trees": int(model.booster_.num_trees()),
        "depth": args.depth,
        "monotone": args.monotone,
        "weight_alpha": args.weight_alpha,
        "onnx_input": "input",
        "target": args.target,
        "onnx_score_output_index": 0 if hits else 1,
        "metrics": metrics,
        "feature_importance_gain": dict(
            zip(FEATURES, (float(v) for v in model.booster_.feature_importance(importance_type="gain")))
        ),
    }
    (args.out_dir / "metadata.json").write_text(json.dumps(metadata, indent=2) + "\n")
    print(f"wrote {onnx_path}, golden.csv, scores.f32 and metadata.json")

    try:
        import mlflow
    except ImportError:
        return
    mlflow.set_tracking_uri((Path("mlruns").resolve()).as_uri())
    mlflow.set_experiment("velocache-admission")
    with mlflow.start_run():
        mlflow.log_params({"cache_bytes": args.cache_bytes, "beta": args.beta, "trees": args.trees, "depth": args.depth})
        mlflow.log_metrics(metrics)
        mlflow.log_artifacts(str(args.out_dir))


if __name__ == "__main__":
    main()
