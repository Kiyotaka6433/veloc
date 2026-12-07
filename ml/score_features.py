"""Score every row of a feature file with an exported model.

Used to predict how a model trained on one part of a trace will do on a later part:
`tools featurize` the later part, score it here, and pass the result to
`tools replay-plan --scores`. Scoring goes through ONNX Runtime, the same engine the
proxy uses, so these are the numbers the live system will compute.

    python ml/score_features.py --model ml/models/run1/admission.onnx \
        --features data/features-later.csv.gz --out data/scores-later.f32
"""

from __future__ import annotations

import argparse
from pathlib import Path

import numpy as np
import onnxruntime as ort
import pandas as pd

from train_admission import FEATURES


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--model", type=Path, required=True)
    parser.add_argument("--features", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--zero-types", action="store_true",
                        help="set the nine type columns to 0, for a model trained on another trace "
                             "whose type numbers mean something else")
    args = parser.parse_args()

    frame = pd.read_csv(args.features, usecols=FEATURES, dtype={name: "float32" for name in FEATURES})
    x = frame[FEATURES].to_numpy(dtype=np.float32)
    if args.zero_types:
        x[:, [FEATURES.index(f"type_{i}") for i in range(1, 10)]] = 0
    session = ort.InferenceSession(str(args.model), providers=["CPUExecutionProvider"])
    # A regressor has one output; a classifier has labels and then per-class probabilities.
    classifier = len(session.get_outputs()) > 1
    parts = []
    for i in range(0, len(x), 1_000_000):
        outputs = session.run(None, {"input": x[i : i + 1_000_000]})
        parts.append(np.asarray(outputs[1])[:, 1] if classifier else np.asarray(outputs[0]).reshape(-1))
    scores = np.concatenate(parts)
    scores.astype("<f4").tofile(args.out)
    print(f"wrote {len(scores):,} scores to {args.out} (mean {scores.mean():.4f})")


if __name__ == "__main__":
    main()
