"""Summarise a directory written by run-journeys.sh as Markdown. Standard library only.

    python bench/summarize_journeys.py bench/results/journeys
"""

from __future__ import annotations

import json
import re
import sys
from pathlib import Path

STEPS = ["user", "user_orders", "order", "tracking", "catalog", "all"]


def mean(values: list[float]) -> float:
    return sum(values) / len(values)


def spread(values: list[float], fmt: str = "%.1f") -> str:
    if len(values) == 1:
        return fmt % values[0]
    return f"{fmt % mean(values)} ({fmt % min(values)}–{fmt % max(values)})"


def main() -> None:
    directory = Path(sys.argv[1])
    runs: dict[str, list[dict]] = {"off": [], "on": []}
    for result in sorted(directory.glob("prefetch-*-run*.json")):
        match = re.fullmatch(r"prefetch-(off|on)-run(\d+)\.json", result.name)
        if not match:
            continue
        stem = result.name[: -len(".json")]
        row = json.loads(result.read_text())
        row["origin_reads"] = int((directory / f"{stem}.origin.txt").read_text().split("=")[1])
        proxy = json.loads((directory / f"{stem}.proxy.json").read_text())
        row["proxy"] = next(v for v in proxy.values() if isinstance(v, dict) and "requests" in v)
        runs[match.group(1)].append(row)
    off, on = runs["off"], runs["on"]
    print(f"runs: {len(off)} off, {len(on)} on; requests per run: {off[0]['requests']}; "
          f"errors: {sum(r['errors'] for r in off + on)}\n")
    print("| Step | Requests | Hit ratio off | Hit ratio on | p50 off | p50 on | p99 off | p99 on |")
    print("|---|---|---|---|---|---|---|---|")
    for step in STEPS:
        def col(rows: list[dict], field: str, scale: float = 1.0, fmt: str = "%.1f") -> str:
            return spread([scale * r["steps"][step][field] for r in rows], fmt)

        print(f"| {step} | {off[0]['steps'][step]['requests']} | {col(off, 'hit_ratio', 100)} % "
              f"| {col(on, 'hit_ratio', 100)} % | {col(off, 'p50_ms')} ms | {col(on, 'p50_ms')} ms "
              f"| {col(off, 'p99_ms')} ms | {col(on, 'p99_ms')} ms |")
    reads_off = mean([r["origin_reads"] for r in off])
    reads_on = mean([r["origin_reads"] for r in on])
    print(f"\norigin requests per run (warm-up included): off {reads_off:.0f}, on {reads_on:.0f} "
          f"({100 * (reads_on / reads_off - 1):+.1f} %)")
    for key in ("prefetchIssued", "prefetchUsed", "prefetchPrecision", "prefetchAlreadyCached", "prefetchSkipped",
                "prefetchFailed"):
        print(f"{key}: {spread([float(r['proxy'][key]) for r in on], '%.3f' if 'Precision' in key else '%.0f')}")


if __name__ == "__main__":
    main()
