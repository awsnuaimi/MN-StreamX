"""Screen runtime settings in separate processes, then stress test against a fresh baseline."""
import argparse
import json
import math
from pathlib import Path
import statistics
import subprocess
import sys

from benchmark_pl_ar import EXTRA_SAMPLES, SAMPLES
from phase3_profiles import PROFILES, profile_metadata
from prepare_pl_ar import write_json

SCREEN_ROUNDS = 2
STRESS_ROUNDS = 20
MIN_PEAK_SAVING_MIB = 10.0
TARGET_PEAK_MIB = 300.0
MEDIAN_RATIO = 1.05
P95_RATIO = 1.15
MAX_RETAINED_GROWTH_MIB = 15.0


def p95(values):
    if not values:
        raise ValueError("Empty latency sample")
    return sorted(values)[math.ceil(len(values) * 0.95) - 1]


def finite_positive(value):
    return isinstance(value, (int, float)) and math.isfinite(value) and value > 0


def summarize(report, rounds, name):
    expected = [(n, text) for n in range(1, rounds + 1)
                for text, _ in SAMPLES + EXTRA_SAMPLES]
    samples = report["samples"]
    if [(s["round"], s["polish"]) for s in samples] != expected:
        raise ValueError("Unexpected sample sequence")
    if not all(s["eos"] is True and s["output"].strip() for s in samples):
        raise ValueError("Incomplete translation")
    if (report["runtime_profile"] != profile_metadata(name, PROFILES[name])
            or report["memory_method"] != "linux-proc-status-v1"
            or report["decoder_layout"] != ("merged" if PROFILES[name].merged else "split")
            or report["rounds"] != rounds or report["case_count"] != len(SAMPLES + EXTRA_SAMPLES)
            or report["threads"] != PROFILES[name].threads):
        raise ValueError("Unexpected worker settings")
    peak = report["peak_rss_mib"]
    baseline = report["baseline_rss_mib"]
    released = [s["released_rss_mib"] for s in samples]
    latency = [s["total_ms"] for s in samples]
    first = [s["first_token_ms"] for s in samples]
    if (not all(finite_positive(v) for v in [peak, baseline, report["final_rss_mib"], *released, *latency, *first])
            or max([baseline, report["final_rss_mib"], *released]) > peak):
        raise ValueError("Invalid measurement")
    size = len(SAMPLES + EXTRA_SAMPLES)
    early = statistics.median(released[size:2 * size])
    late = statistics.median(released[-size:])
    return {"profile": name, "samples": len(samples), "peak_rss_mib": peak,
            "peak_minus_baseline_mib": round(peak - baseline, 2),
            "final_rss_mib": report["final_rss_mib"],
            "median_released_rss_mib": statistics.median(released),
            "retained_growth_mib": round(late - early, 2),
            "median_ms": statistics.median(latency), "p95_ms": p95(latency),
            "median_first_token_ms": statistics.median(first),
            "below_300_mib": peak < TARGET_PEAK_MIB}


def compare(base, candidate, base_summary, candidate_summary, stress=False):
    a, b = base_summary, candidate_summary
    checks = {
        "same_host_runtime": all(base[k] == candidate[k] for k in ("machine", "ort", "platform", "rounds", "case_count")),
        "identical_output": [(s["round"], s["polish"], s["output"]) for s in base["samples"]] ==
                            [(s["round"], s["polish"], s["output"]) for s in candidate["samples"]],
        "peak_saving": a["peak_rss_mib"] - b["peak_rss_mib"] >= MIN_PEAK_SAVING_MIB,
        "median_latency": b["median_ms"] <= a["median_ms"] * MEDIAN_RATIO,
        "p95_latency": b["p95_ms"] <= a["p95_ms"] * P95_RATIO,
    }
    if stress:
        checks["retained_growth"] = b["retained_growth_mib"] <= MAX_RETAINED_GROWTH_MIB
        checks["retained_memory"] = b["median_released_rss_mib"] <= a["median_released_rss_mib"] + 5.0
    return {"eligible": all(checks.values()), "checks": checks,
            "peak_saved_mib": round(a["peak_rss_mib"] - b["peak_rss_mib"], 2),
            "target_met": b["below_300_mib"]}


def worker(root, folder, name, rounds, stage):
    dest = root / f"phase3-{stage}-{name}.json"
    cmd = [sys.executable, str(Path(__file__).with_name("benchmark_pl_ar.py")),
           str(folder), str(dest), "--rounds", str(rounds), "--extended", "--profile", name]
    if PROFILES[name].merged:
        cmd.append("--merged")
    subprocess.run(cmd, check=True, timeout=900)
    return json.loads(dest.read_text(encoding="utf-8"))


def run(root):
    destination = root / "phase3-report.json"
    report = {"status": "started", "android_validated": False, "armv7_validated": False,
              "arm64_validated": False, "screen": {}, "stress": {},
              "thresholds": {"min_peak_saving_mib": MIN_PEAK_SAVING_MIB,
                             "target_peak_mib_exclusive": TARGET_PEAK_MIB,
                             "median_ratio": MEDIAN_RATIO, "p95_ratio": P95_RATIO,
                             "max_retained_growth_mib": MAX_RETAINED_GROWTH_MIB},
              "limitations": ["Linux x86-64 CPU host only; excludes Vosk and playback.",
                              "malloc_trim is a glibc experiment, not an Android implementation.",
                              "Repeated 12-sentence corpus tests stability, not broad translation quality.",
                              "RSS and VmHWM are process measurements, not Android PSS."]}
    split = root / "candidate"
    merged = root / "merged-candidate"
    if not merged.is_dir():
        merged = root / "merged-experiment"
    try:
        base = worker(root, split, "baseline", SCREEN_ROUNDS, "screen")
        base_summary = summarize(base, SCREEN_ROUNDS, "baseline")
        report["screen"]["baseline"] = base_summary
        write_json(destination, report)
        candidates = []
        for name, profile in PROFILES.items():
            if name == "baseline":
                continue
            folder = merged if profile.merged else split
            try:
                if not folder.is_dir():
                    raise FileNotFoundError(folder)
                result = worker(root, folder, name, SCREEN_ROUNDS, "screen")
                summary = summarize(result, SCREEN_ROUNDS, name)
                decision = compare(base, result, base_summary, summary)
                report["screen"][name] = {**summary, "comparison": decision}
                if decision["eligible"]:
                    candidates.append((summary["peak_rss_mib"], summary["median_ms"], name))
            except Exception as exc:
                report["screen"][name] = {"error": f"{type(exc).__name__}: {exc}"}
            write_json(destination, report)
        stress_base = worker(root, split, "baseline", STRESS_ROUNDS, "stress")
        stress_summary = summarize(stress_base, STRESS_ROUNDS, "baseline")
        report["stress"]["baseline"] = stress_summary
        write_json(destination, report)
        # Stress the two best screen candidates; do not silently approve screen-only results.
        accepted = []
        for _, _, name in sorted(candidates)[:2]:
            try:
                result = worker(root, merged if PROFILES[name].merged else split, name, STRESS_ROUNDS, "stress")
                summary = summarize(result, STRESS_ROUNDS, name)
                decision = compare(stress_base, result, stress_summary, summary, stress=True)
                report["stress"][name] = {**summary, "comparison": decision}
                if decision["eligible"]:
                    accepted.append((summary["peak_rss_mib"], summary["median_ms"], name))
            except Exception as exc:
                report["stress"][name] = {"error": f"{type(exc).__name__}: {exc}"}
            write_json(destination, report)
        report["recommended_host_profile"] = min(accepted)[2] if accepted else None
        report["status"] = "host-profile-accepted" if accepted else "no-host-improvement-accepted"
        report["target_met"] = bool(accepted and min(accepted)[0] < TARGET_PEAK_MIB)
    except Exception as exc:
        report["status"] = "phase3-error"
        report["error"] = f"{type(exc).__name__}: {exc}"
        raise
    finally:
        write_json(destination, report)
        print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    run(parser.parse_args().output)