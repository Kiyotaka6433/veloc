"""Summarise a directory written by run-benchmark.sh.

Prints a Markdown table (mean over runs, with the lowest and highest run) and writes a
bar chart of predicted against measured object hit ratio as an SVG. Standard library only.

    python bench/summarize.py bench/results/live --svg docs/live-benchmark.svg
"""

from __future__ import annotations

import argparse
import json
import re
from pathlib import Path

LABELS = {
    "lru": "Redis LRU, store every miss",
    "lfu": "Redis LFU, store every miss",
    "velo": "Size-weighted sketch admission",
    "learned": "Learned model admission",
}


def read_pairs(path: Path, separator: str) -> dict[str, str]:
    pairs = {}
    for line in path.read_text().splitlines():
        if separator in line:
            key, value = line.split(separator, 1)
            pairs[key.strip()] = value.strip()
    return pairs


def spread(values: list[float], fmt: str) -> str:
    mean = sum(values) / len(values)
    if len(values) == 1:
        return fmt % mean
    return f"{fmt % mean} ({fmt % min(values)}–{fmt % max(values)})"


def collect(directory: Path) -> tuple[dict[str, str], dict[str, list[dict]]]:
    plan = read_pairs(directory / "plan.txt", "=")
    runs: dict[str, list[dict]] = {}
    for result in sorted(directory.glob("*-run*.json")):
        match = re.fullmatch(r"(\w+)-run(\d+)\.json", result.name)
        if not match:
            continue
        arm = match.group(1)
        stem = result.name[: -len(".json")]
        row = json.loads(result.read_text())
        row["redis"] = read_pairs(directory / f"{stem}.redis.txt", ":")
        row["proxy"] = json.loads((directory / f"{stem}.proxy.json").read_text())[arm]
        runs.setdefault(arm, []).append(row)
    return plan, runs


def table(plan: dict[str, str], runs: dict[str, list[dict]]) -> str:
    lines = [
        "| Arm | Predicted object hit | Measured object hit | Measured byte hit | Latency p50 | Latency p99 "
        "| Stores to Redis | Redis evictions | Redis memory | Failed requests |",
        "|---|---|---|---|---|---|---|---|---|---|",
    ]
    for arm in LABELS:
        rows = runs.get(arm)
        if not rows:
            continue
        predicted = plan.get(f"sim_{arm}_object_hit")
        lines.append(
            "| {} | {} | {} | {} | {} ms | {} ms | {} | {} | {} MB | {} |".format(
                LABELS[arm],
                "%.1f %%" % (100 * float(predicted)) if predicted else "n/a",
                spread([100 * r["object_hit_ratio"] for r in rows], "%.2f") + " %",
                spread([100 * r["byte_hit_ratio"] for r in rows], "%.2f") + " %",
                spread([r["latency_ms"]["p50"] for r in rows], "%.1f"),
                spread([r["latency_ms"]["p99"] for r in rows], "%.1f"),
                spread([r["proxy"]["admitted"] for r in rows], "%.0f"),
                spread([float(r["redis"]["evicted_keys"]) for r in rows], "%.0f"),
                spread([float(r["redis"]["used_memory"]) / 1e6 for r in rows], "%.1f"),
                sum(r["errors"] for r in rows),
            )
        )
    return "\n".join(lines)


def chart(plan: dict[str, str], runs: dict[str, list[dict]]) -> str:
    arms = [arm for arm in LABELS if arm in runs]
    width, height, left, bottom, top = 640, 340, 56, 60, 30
    plot_h = height - bottom - top
    measured = {arm: [100 * r["object_hit_ratio"] for r in runs[arm]] for arm in arms}
    predicted = {arm: 100 * float(plan.get(f"sim_{arm}_object_hit", 0)) for arm in arms}
    top_value = max(max(max(v) for v in measured.values()), max(predicted.values()))
    ceiling = 5 * (int(top_value / 5) + 1)

    def y(value: float) -> float:
        return top + plot_h * (1 - value / ceiling)

    group = (width - left - 20) / len(arms)
    bar = group * 0.3
    out = [
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {width} {height}" font-family="sans-serif" '
        f'font-size="12">',
        f'<rect width="{width}" height="{height}" fill="white"/>',
        f'<text x="{left}" y="18" font-size="14" font-weight="bold">Object hit ratio: simulator prediction '
        f"against live Redis</text>",
    ]
    for tick in range(0, ceiling + 1, 5):
        out.append(f'<line x1="{left}" x2="{width - 20}" y1="{y(tick):.1f}" y2="{y(tick):.1f}" stroke="#ddd"/>')
        out.append(f'<text x="{left - 8}" y="{y(tick) + 4:.1f}" text-anchor="end">{tick} %</text>')
    for i, arm in enumerate(arms):
        x0 = left + i * group + group * 0.17
        mean = sum(measured[arm]) / len(measured[arm])
        out.append(f'<rect x="{x0:.1f}" y="{y(predicted[arm]):.1f}" width="{bar:.1f}" '
                   f'height="{y(0) - y(predicted[arm]):.1f}" fill="#9aa5b1"/>')
        out.append(f'<rect x="{x0 + bar + 4:.1f}" y="{y(mean):.1f}" width="{bar:.1f}" '
                   f'height="{y(0) - y(mean):.1f}" fill="#2f6fb0"/>')
        cx = x0 + bar + 4 + bar / 2
        out.append(f'<line x1="{cx:.1f}" x2="{cx:.1f}" y1="{y(max(measured[arm])):.1f}" '
                   f'y2="{y(min(measured[arm])):.1f}" stroke="black" stroke-width="1.5"/>')
        out.append(f'<text x="{x0 + bar / 2:.1f}" y="{y(predicted[arm]) - 5:.1f}" text-anchor="middle">'
                   f"{predicted[arm]:.1f}</text>")
        out.append(f'<text x="{cx:.1f}" y="{y(max(measured[arm])) - 5:.1f}" text-anchor="middle">{mean:.1f}</text>')
        words = LABELS[arm].split(", ")[0].split(" admission")[0]
        out.append(f'<text x="{x0 + bar + 2:.1f}" y="{height - bottom + 18}" text-anchor="middle">{words}</text>')
    legend_y = height - 16
    out.append(f'<rect x="{left}" y="{legend_y - 10}" width="12" height="12" fill="#9aa5b1"/>')
    out.append(f'<text x="{left + 18}" y="{legend_y}">predicted by the simulator</text>')
    out.append(f'<rect x="{left + 200}" y="{legend_y - 10}" width="12" height="12" fill="#2f6fb0"/>')
    out.append(f'<text x="{left + 218}" y="{legend_y}">measured (mean; line spans lowest to highest run)</text>')
    out.append("</svg>")
    return "\n".join(out) + "\n"


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--svg", type=Path, help="write the chart here")
    args = parser.parse_args()
    plan, runs = collect(args.directory)
    if not runs:
        raise SystemExit(f"no *-run*.json files in {args.directory}")
    print(f"runs per arm: {', '.join(f'{arm} {len(rows)}' for arm, rows in runs.items())}\n")
    print(table(plan, runs))
    for arm, rows in runs.items():
        proxy = rows[-1]["proxy"]
        extra = {k: proxy[k] for k in ("cacheErrors", "cacheSkipped", "cacheRefusedWrites", "modelScored",
                                       "modelFallbacks", "modelOverBudget") if k in proxy}
        print(f"\n{arm} (last run): {extra}")
    if args.svg:
        args.svg.parent.mkdir(parents=True, exist_ok=True)
        args.svg.write_text(chart(plan, runs), encoding="utf-8")
        print(f"\nwrote {args.svg}")


if __name__ == "__main__":
    main()
