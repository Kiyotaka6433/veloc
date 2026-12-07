"""Single-row ONNX scoring time per model, one thread, after warm-up (relative comparison)."""
import sys
import time
import json
from pathlib import Path

import numpy as np
import onnxruntime as ort
import pandas as pd

rows = pd.read_csv("data/features-upload-scaled-bench.csv.gz", nrows=20000)
features = json.loads(Path("ml/models/upload-scaled-hits/metadata.json").read_text())["features"]
x = rows[features].to_numpy(dtype=np.float32)
for name in sys.argv[1:]:
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 1
    opts.inter_op_num_threads = 1
    s = ort.InferenceSession(f"ml/models/{name}/admission.onnx", opts, providers=["CPUExecutionProvider"])
    trees = json.loads(Path(f"ml/models/{name}/metadata.json").read_text())["trees"]
    for i in range(3000):
        s.run(None, {"input": x[i : i + 1]})
    t = np.empty(15000)
    for i in range(15000):
        a = time.perf_counter_ns()
        s.run(None, {"input": x[i : i + 1]})
        t[i] = time.perf_counter_ns() - a
    p = np.percentile(t, [50, 99, 99.9]) / 1000
    size = Path(f"ml/models/{name}/admission.onnx").stat().st_size // 1024
    print(f"{name:22s} trees {trees:4d}  onnx {size:5d} KB  p50 {p[0]:6.1f} us  p99 {p[1]:6.1f} us  p99.9 {p[2]:6.1f} us")
