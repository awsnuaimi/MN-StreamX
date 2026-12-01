"""Run isolated lifecycle profiles and stress the most useful trade-offs."""
import argparse
from dataclasses import asdict
import json
import math
from pathlib import Path
import statistics
import subprocess
import sys

from benchmark_pl_ar import SAMPLES, EXTRA_SAMPLES
from phase4_lifecycle import POLICIES
from prepare_pl_ar import write_json

SCREEN_ROUNDS = 2
STRESS_ROUNDS = 20
TARGET_MIB = 300


def p95(values):
    return sorted(values)[math.ceil(.95 * len(values)) - 1]


def samples(report):
    return [s for group in report["groups"] for s in group["samples"]]


def summary(report, name, rounds):
    policy = POLICIES[name]
    if report["policy"] != name or report["settings"] != asdict(policy) or report["rounds"] != rounds:
        raise ValueError("Wrong policy or rounds")
    rows = samples(report)
    expected = [(r, t) for r in range(1, rounds + 1) for t, _ in SAMPLES + EXTRA_SAMPLES]
    if [(s["round"], s["polish"]) for s in rows] != expected or not all(s["eos"] is True and s["output"].strip() for s in rows):
        raise ValueError("Incorrect or incomplete output sequence")
    groups = report["groups"]
    if any(not 1 <= g["size"] <= policy.group or g["size"] != len(g["samples"]) for g in groups):
        raise ValueError("Invalid group size")
    peak = report["peak_rss_mib"]
    released = [g["released_rss_mib"] for g in groups]
    for value in [peak, report["baseline_rss_mib"], report["final_rss_mib"], *released]:
        if not math.isfinite(value) or not 0 < value <= peak:
            raise ValueError("Invalid memory measurement")
    for g in groups:
        if not math.isfinite(g["elapsed_ms"]) or g["elapsed_ms"] <= 0:
            raise ValueError("Invalid elapsed time")
        if any(not math.isfinite(g[k]) or g[k] < 0 for k in ("load_ms", "inference_ms", "cleanup_ms")):
            raise ValueError("Invalid stage timing")
        if not 0 <= g["loads"] <= (2 if policy.merged else 3):
            raise ValueError("Invalid session count")
        if any(not math.isfinite(s["ready_ms"]) or not 0 < s["ready_ms"] <= g["elapsed_ms"] + .01 for s in g["samples"]):
            raise ValueError("Invalid delivery time")
    n = len(rows)
    total = sum(g["elapsed_ms"] for g in groups)
    block = len(SAMPLES + EXTRA_SAMPLES) // policy.group
    growth = statistics.median(released[-block:]) - statistics.median(released[:block])
    return {"samples": n, "peak_rss_mib": peak,
            "incremental_peak_mib": round(peak - report["baseline_rss_mib"], 2),
            "final_rss_mib": report["final_rss_mib"], "median_released_rss_mib": statistics.median(released),
            "retained_growth_mib": round(growth, 2), "target_met": peak < TARGET_MIB,
            "ms_per_sentence": total / n, "sentences_per_second": 1000 * n / total,
            "p95_ready_ms": p95([s["ready_ms"] for s in rows]),
            "p95_group_ms": p95([g["elapsed_ms"] for g in groups]),
            "loads_per_sentence": sum(g["loads"] for g in groups) / n,
            **{k + "_per_sentence": sum(g[k] for g in groups) / n for k in
               ("load_ms", "inference_ms", "cleanup_ms")}}


def compare(base, candidate, a, b, stress=False):
    checks = {
        "same_host": all(base[k] == candidate[k] for k in ("platform", "machine", "ort", "rounds")),
        "exact_text_parity": [s["output"] for s in samples(base)] == [s["output"] for s in samples(candidate)],
        "memory_saving": a["peak_rss_mib"] - b["peak_rss_mib"] >= 10,
        "throughput": b["ms_per_sentence"] <= a["ms_per_sentence"] * 1.05,
        # Grouping reduces amortized work, but must not hide individual delivery delay.
        "delivery": b["p95_ready_ms"] <= max(1000, a["p95_ready_ms"] * 2),
    }
    if stress:
        checks["retained_growth"] = b["retained_growth_mib"] <= 15
    return {"checks": checks, "eligible": all(checks.values()),
            "peak_saved_mib": round(a["peak_rss_mib"] - b["peak_rss_mib"], 2)}


def select_stress(screen):
    valid = [(name, row) for name, row in screen.items() if name != "baseline" and "comparison" in row
             and row["comparison"]["checks"]["same_host"] and row["comparison"]["checks"]["exact_text_parity"]]
    if not valid:
        return []
    # Always stress the lowest-memory profile even if the screen speed gate failed.
    low = min(valid, key=lambda x: x[1]["peak_rss_mib"])[0]
    eligible = [x for x in valid if x[1]["comparison"]["eligible"]]
    fast = min(eligible or valid, key=lambda x: x[1]["ms_per_sentence"])[0]
    return list(dict.fromkeys([low, fast]))


def worker(root, name, rounds, stage):
    folder = root / "candidate"
    if POLICIES[name].merged:
        folder = root / "merged-candidate"
        if not folder.is_dir():
            folder = root / "merged-experiment"
    dest = root / f"phase4-{stage}-{name}.json"
    subprocess.run([sys.executable, str(Path(__file__).with_name("phase4_lifecycle.py")),
                    str(folder), str(dest), "--policy", name, "--rounds", str(rounds)],
                   check=True, timeout=1200)
    return json.loads(dest.read_text(encoding="utf-8"))


def run(root):
    dest = root / "phase4-report.json"
    report = {"status": "started", "screen": {}, "stress": {}, "android_validated": False,
              "armv7_validated": False, "arm64_validated": False,
              "target_peak_mib_exclusive": TARGET_MIB,
              "limitations": ["Linux x86-64 text-only; excludes Vosk and playback.",
                              "All sentences in each group assumed ready; no capture/queue waiting measured.",
                              "Group results preserve sentence boundaries; no batched tensor inference.",
                              "Warm decoder may overlap encoder in memory; no device admission guarantee.",
                              "Group-trim is glibc-only, not Android-portable.",
                              "Output parity is not semantic quality assessment."]}
    try:
        for stage, rounds in (("screen", SCREEN_ROUNDS), ("stress", STRESS_ROUNDS)):
            base = worker(root, "baseline", rounds, stage)
            a = summary(base, "baseline", rounds)
            report[stage]["baseline"] = a
            names = [n for n in POLICIES if n != "baseline"] if stage == "screen" else select_stress(report["screen"])
            write_json(dest, report)
            for name in names:
                try:
                    candidate = worker(root, name, rounds, stage)
                    b = summary(candidate, name, rounds)
                    report[stage][name] = {**b, "comparison": compare(base, candidate, a, b, stress=stage == "stress")}
                except Exception as exc:
                    report[stage][name] = {"error": f"{type(exc).__name__}: {exc}"}
                write_json(dest, report)
        qualified = [(row["peak_rss_mib"], row["ms_per_sentence"], name) for name, row in report["stress"].items()
                     if row.get("comparison", {}).get("eligible")]
        report["recommended_host_policy"] = min(qualified)[2] if qualified else None
        report["status"] = "host-policy-accepted" if qualified else "no-host-improvement-accepted"
        report["target_met"] = bool(qualified and min(qualified)[0] < TARGET_MIB)
    except Exception as exc:
        report["status"] = "phase4-error"
        report["error"] = f"{type(exc).__name__}: {exc}"
        raise
    finally:
        write_json(dest, report)
        print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--output", type=Path, required=True)
    run(p.parse_args().output)