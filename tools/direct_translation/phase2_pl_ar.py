"""Compare split and merged INT8 decoders on Linux; never approve Android deployment."""
import argparse
import json
from pathlib import Path
import shutil
import subprocess
import sys

from benchmark_pl_ar import MERGED_GRAPH, SAMPLES, EXTRA_SAMPLES
from prepare_pl_ar import GRAPHS, make_manifest, write_json

ROUNDS = 2
PEAK_TOLERANCE_MIB = 5.0
LATENCY_TOLERANCE = 1.05


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def compare(split, merged, split_bytes, merged_bytes):
    expected = [(r, text) for r in range(1, ROUNDS + 1)
                for text, _ in SAMPLES + EXTRA_SAMPLES]
    def complete(report):
        samples = report["samples"]
        return ([(s["round"], s["polish"]) for s in samples] == expected
                and all(s["eos"] is True and bool(s["output"].strip()) for s in samples))
    both_complete = complete(split) and complete(merged)
    identical = both_complete and all(a["output"] == b["output"] for a, b in
                                       zip(split["samples"], merged["samples"]))
    valid_memory = all(r["memory_method"] == "linux-proc-status-v1"
                       and 0 < r["baseline_rss_mib"] <= r["peak_rss_mib"]
                       for r in (split, merged))
    comparable = all(split[k] == merged[k] for k in ("machine", "ort", "threads", "rounds", "case_count"))
    checks = {
        "complete_samples": both_complete,
        "identical_output": identical,
        "same_benchmark_settings": comparable,
        "valid_memory_measurement": valid_memory,
        "smaller_package": 0 < merged_bytes < split_bytes,
        "peak_within_tolerance": valid_memory and merged["peak_rss_mib"] <= split["peak_rss_mib"] + PEAK_TOLERANCE_MIB,
        "median_within_tolerance": 0 < merged["median_total_ms"] <= split["median_total_ms"] * LATENCY_TOLERANCE,
    }
    return {"accepted_for_host_experiments": all(checks.values()), "checks": checks,
            "split_bytes": split_bytes, "merged_bytes": merged_bytes,
            "bytes_saved": split_bytes - merged_bytes,
            "peak_delta_mib": round(merged["peak_rss_mib"] - split["peak_rss_mib"], 2),
            "median_delta_ms": merged["median_total_ms"] - split["median_total_ms"],
            "peak_tolerance_mib": PEAK_TOLERANCE_MIB, "latency_tolerance_ratio": LATENCY_TOLERANCE}


def inspect_graph(path):
    import onnx
    model = onnx.load(str(path), load_external_data=False)
    onnx.checker.check_model(str(path))
    operators = set()
    def walk(graph):
        for tensor in graph.initializer:
            if tensor.data_location == onnx.TensorProto.EXTERNAL:
                raise ValueError(f"External weights are unsupported: {path.name}")
        for node in graph.node:
            operators.add(f"{node.domain or 'ai.onnx'}:{node.op_type}")
            for attr in node.attribute:
                if attr.type == onnx.AttributeProto.GRAPH:
                    walk(attr.g)
                elif attr.type == onnx.AttributeProto.GRAPHS:
                    for subgraph in attr.graphs:
                        walk(subgraph)
    walk(model.graph)
    return {"graph": path.name, "bytes": path.stat().st_size,
            "opsets": {op.domain or "ai.onnx": op.version for op in model.opset_import},
            "operators": sorted(operators)}


def merge_candidate(split, merged):
    from optimum.onnx.graph_transformations import merge_decoders
    merged.mkdir()
    for path in split.iterdir():
        if path.is_file() and path.name not in (*GRAPHS[1:], "manifest.json"):
            shutil.copy2(path, merged / path.name)
    merge_decoders(split / GRAPHS[1], split / GRAPHS[2],
                   save_path=merged / MERGED_GRAPH, strict=False)
    inventory = [inspect_graph(merged / name) for name in (GRAPHS[0], MERGED_GRAPH)]
    if "ai.onnx:If" not in inventory[1]["operators"]:
        raise ValueError("Merged graph does not have a conditional decoder")
    manifest = make_manifest(merged)
    manifest.update({"decoder_layout": "merged", "android_validated": False,
                     "experimental": True})
    write_json(merged / "manifest.json", manifest)
    return inventory


def worker(folder, destination, merged=False):
    cmd = [sys.executable, str(Path(__file__).with_name("benchmark_pl_ar.py")),
           str(folder), str(destination), "--rounds", str(ROUNDS), "--extended"]
    if merged:
        cmd.append("--merged")
    subprocess.run(cmd, check=True, timeout=600)
    return read_json(destination)


def run(root):
    split, merged = root / "candidate", root / "merged-experiment"
    approved = root / "merged-candidate"
    if merged.exists() or approved.exists():
        raise FileExistsError("Use a fresh output directory for Phase 2")
    report = {"status": "started", "android_validated": False,
              "armv7_validated": False, "arm64_validated": False,
              "limitations": ["Linux CPU host only; RSS is process memory, not Android PSS.",
                              "Text parity is not a full translation-quality assessment.",
                              "Operator inventory is not proof of Android kernel support."]}
    destination = root / "phase2-report.json"
    try:
        # The exporter has already exited before this script starts.
        baseline = worker(split, root / "phase2-split.json")
        report["split"] = baseline
        report["status"] = "split-measured"
        write_json(destination, report)
        report["merged_graphs"] = merge_candidate(split, merged)
        experiment = worker(merged, root / "phase2-merged.json", merged=True)
        report["merged"] = experiment
        report["comparison"] = compare(baseline, experiment,
                                        make_manifest(split)["total_bytes"],
                                        make_manifest(merged)["total_bytes"])
        accepted = report["comparison"]["accepted_for_host_experiments"]
        report["status"] = "host-merged-accepted" if accepted else "host-merged-rejected"
        if accepted:
            merged.rename(approved)
    except Exception as exc:
        report["status"] = "phase2-error"
        report["error"] = f"{type(exc).__name__}: {exc}"
        raise
    finally:
        write_json(destination, report)
        print(json.dumps({"status": report["status"], "comparison": report.get("comparison"),
                          "error": report.get("error")}, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    run(parser.parse_args().output)