"""Experimental PL->AR model build; never publishes or activates an Android model."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import sys

MODEL = "Helsinki-NLP/opus-mt-pl-ar"
REVISION = "0284a0a28fef5f4a87984e1887a6fd64cdb58604"
PREFIX = ">>ara<<"
GRAPHS = ("encoder_model.onnx", "decoder_model.onnx", "decoder_with_past_model.onnx")
METADATA = ("config.json", "vocab.json", "source.spm", "target.spm", "tokenizer_config.json")


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def write_json(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def make_manifest(folder):
    paths = sorted(p for p in folder.iterdir() if p.is_file() and p.name != "manifest.json")
    assets = [{"path": p.name, "bytes": p.stat().st_size, "sha256": digest(p)} for p in paths]
    return {"schema": 1, "experimental": True, "source": "pl", "target": "ar",
            "upstream": MODEL, "revision": REVISION, "target_prefix": PREFIX,
            "license": "Apache-2.0", "quantization": "dynamic-uint8-weights",
            "total_bytes": sum(a["bytes"] for a in assets), "assets": assets}


def validate_metadata(folder):
    cfg = json.loads((folder / "config.json").read_text(encoding="utf-8"))
    vocab = json.loads((folder / "vocab.json").read_text(encoding="utf-8"))
    size = cfg["vocab_size"]
    if cfg["model_type"] != "marian" or not 1000 <= size <= 100000:
        raise ValueError("Unsupported Marian model dimensions")
    if len(vocab) != size or set(vocab.values()) != set(range(size)):
        raise ValueError("Non-contiguous vocabulary")
    if PREFIX not in vocab or "<unk>" not in vocab or vocab.get("</s>") != cfg["eos_token_id"]:
        raise ValueError("Missing or inconsistent Arabic language token / EOS / UNK")
    for key in ("decoder_start_token_id", "pad_token_id", "eos_token_id"):
        if not 0 <= cfg[key] < size:
            raise ValueError(f"Invalid token: {key}")
    for name in ("source.spm", "target.spm"):
        if (folder / name).stat().st_size == 0:
            raise ValueError(f"Empty tokenizer: {name}")
    return cfg


def run(output):
    import onnx
    from huggingface_hub import snapshot_download
    from optimum.exporters.onnx import main_export
    from onnxruntime.quantization import QuantType, quantize_dynamic

    output.mkdir(parents=True, exist_ok=False)
    fp32 = output / "fp32"
    quant = output / "candidate"
    fp32.mkdir()
    quant.mkdir()
    source = Path(snapshot_download(repo_id=MODEL, revision=REVISION,
                  allow_patterns=[*METADATA, "pytorch_model.bin", "README.md", "generation_config.json"]))
    validate_metadata(source)
    for name in METADATA:
        shutil.copy2(source / name, quant / name)
    shutil.copy2(source / "README.md", quant / "UPSTREAM-README.md")
    shutil.copy2("/usr/share/common-licenses/Apache-2.0", quant / "LICENSE")
    (quant / "NOTICE").write_text(
        f"Original model: {MODEL} ({REVISION})\n"
        "Modified by MN StreamX experimental tooling: exported to ONNX and quantized.\n"
        "Not approved for Android deployment.\n", encoding="utf-8")
    main_export(str(source), output=fp32, task="text2text-generation-with-past",
                opset=17, device="cpu", no_post_process=True, trust_remote_code=False,
                local_files_only=True)
    for name in METADATA:
        shutil.copy2(source / name, fp32 / name)
    graph_stats = []
    for name in GRAPHS:
        original = fp32 / name
        target = quant / name
        if not original.is_file():
            raise RuntimeError(f"Missing exported graph: {name}")
        quantize_dynamic(str(original), str(target), weight_type=QuantType.QUInt8,
                         per_channel=False, op_types_to_quantize=["MatMul", "Gather"],
                         extra_options={"MatMulConstBOnly": True})
        onnx.checker.check_model(str(target))
        graph = onnx.load(str(target), load_external_data=False).graph
        if any(t.data_location == onnx.TensorProto.EXTERNAL for t in graph.initializer):
            raise RuntimeError("Unexpected external weights; candidate is not self-contained")
        quantized = sum(n.op_type in {"MatMulInteger", "QLinearMatMul", "DequantizeLinear"} for n in graph.node)
        if quantized == 0:
            raise RuntimeError(f"No quantized operators: {name}")
        graph_stats.append({"graph": name, "fp32_bytes": original.stat().st_size,
                            "quantized_bytes": target.stat().st_size, "quantized_nodes": quantized})
    validate_metadata(quant)
    write_json(quant / "manifest.json", make_manifest(quant))
    write_json(output / "graph-stats.json", graph_stats)
    worker = Path(__file__).with_name("benchmark_pl_ar.py")
    # Separate processes keep the exporter's PyTorch memory out of the measurement.
    for label, folder in (("fp32", fp32), ("int8", quant)):
        subprocess.run([sys.executable, str(worker), str(folder), str(output / f"{label}.json")], check=True)
    fp = json.loads((output / "fp32.json").read_text(encoding="utf-8"))
    q = json.loads((output / "int8.json").read_text(encoding="utf-8"))
    report = {"status": "host-smoke-passed", "model": MODEL, "revision": REVISION,
              "android_validated": False, "current_bergamot_latency_measured": False,
              "graphs": graph_stats, "candidate_bytes": make_manifest(quant)["total_bytes"],
              "fp32": fp, "int8": q,
              "limitations": ["Linux CPU host, not ARMv7 or Android TV",
                              "Text only; Vosk, playback and Android memory are excluded",
                              "Arabic-script smoke check is not translation quality evaluation"]}
    write_json(output / "report.json", report)
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    run(parser.parse_args().output)