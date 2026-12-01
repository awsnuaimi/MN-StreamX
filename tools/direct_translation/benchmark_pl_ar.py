"""Host-only, serial ONNX benchmark with the application's bounded greedy decoder."""
import argparse
import gc
import json
from pathlib import Path
import platform
import resource
import statistics
import time
import unicodedata

from prepare_pl_ar import GRAPHS, PREFIX, validate_metadata, write_json

SAMPLES = (
    ("Dzień dobry, jak się masz?", "صباح الخير، كيف حالك؟"),
    ("Dzisiaj będzie padał deszcz.", "ستهطل الأمطار اليوم."),
    ("Nie wiem, co się stało.", "لا أعرف ما الذي حدث."),
    ("Pociąg odjeżdża za pięć minut.", "سيغادر القطار بعد خمس دقائق."),
    ("Proszę poczekać, zaraz wrócę.", "يرجى الانتظار، سأعود حالاً."),
    ("Wczoraj rozmawialiśmy o tym problemie, ale nadal nie znaleźliśmy rozwiązania.",
     "تحدثنا أمس عن هذه المشكلة، لكننا لم نجد حلاً بعد."),
)


def rss_mib():
    # GitHub Linux reports ru_maxrss in KiB.
    return resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / 1024


def has_arabic(text):
    return any(c.isalpha() and "ARABIC" in unicodedata.name(c, "") for c in text)


def banned_tokens(history, pad, start):
    banned = {pad, start}
    if len(history) >= 2:
        for i in range(len(history) - 2):
            if history[i:i + 2] == history[-2:]:
                banned.add(history[i + 2])
    if len(history) >= 3 and len(set(history[-3:])) == 1:
        banned.add(history[-1])
    return banned


def benchmark(folder):
    import numpy as np
    import onnxruntime as ort
    import sentencepiece as spm

    cfg = validate_metadata(folder)
    vocab = json.loads((folder / "vocab.json").read_text(encoding="utf-8"))
    reverse = {value: key for key, value in vocab.items()}
    source = spm.SentencePieceProcessor(model_file=str(folder / "source.spm"))
    target = spm.SentencePieceProcessor(model_file=str(folder / "target.spm"))
    start, eos, pad = (cfg[k] for k in ("decoder_start_token_id", "eos_token_id", "pad_token_id"))
    baseline = rss_mib()
    results = []
    options = ort.SessionOptions()
    options.intra_op_num_threads = 2
    options.inter_op_num_threads = 1
    options.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL
    options.enable_cpu_mem_arena = False
    options.enable_mem_pattern = False
    options.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_BASIC

    def load(name):
        return ort.InferenceSession(str(folder / name), sess_options=options, providers=["CPUExecutionProvider"])

    def outputs(session, feed):
        wanted = {item.name for item in session.get_inputs()}
        missing = wanted - feed.keys()
        if missing:
            raise ValueError(f"Missing graph inputs: {sorted(missing)}")
        return dict(zip((item.name for item in session.get_outputs()),
                        session.run(None, {k: v for k, v in feed.items() if k in wanted})))

    for text, reference in SAMPLES:
        began = time.perf_counter()
        ids = [vocab[PREFIX]] + [vocab.get(p, vocab["<unk>"]) for p in source.encode(text, out_type=str)] + [eos]
        if len(ids) > 192:
            raise ValueError("Input too long")
        mask = np.ones((1, len(ids)), dtype=np.int64)
        encoder = load(GRAPHS[0])
        hidden = outputs(encoder, {"input_ids": np.array([ids], dtype=np.int64), "attention_mask": mask})["last_hidden_state"]
        del encoder
        gc.collect()
        encoded_at = time.perf_counter()
        session = load(GRAPHS[1])
        first_cache = {}
        previous = {}
        history = []
        ended = False
        first_token_ms = None
        max_tokens = min(48, max(16, 2 * len(ids) + 12))
        for step in range(max_tokens):
            if step == 1:
                del session
                gc.collect()
                session = load(GRAPHS[2])
            feed = {"input_ids": np.array([[history[-1] if history else start]], dtype=np.int64),
                    "encoder_attention_mask": mask, "encoder_hidden_states": hidden}
            for inp in session.get_inputs():
                if inp.name.startswith("past_key_values."):
                    owner = first_cache if ".encoder." in inp.name else previous
                    present = inp.name.replace("past_key_values.", "present.", 1)
                    if present not in owner:
                        raise ValueError(f"Missing decoder cache: {present}")
                    feed[inp.name] = owner[present]
            result = outputs(session, feed)
            if step == 0:
                first_cache = {k: v for k, v in result.items() if k.startswith("present.") and ".encoder." in k}
            previous = {k: v for k, v in result.items() if k.startswith("present.") and ".decoder." in k}
            scores = result["logits"][0, -1].copy()
            if len(scores) != cfg["vocab_size"] or not np.isfinite(scores).all():
                raise ValueError("Unexpected decoder scores")
            scores[list(banned_tokens(history, pad, start))] = -np.inf
            selected = int(np.argmax(scores))
            if step == 0:
                first_token_ms = round((time.perf_counter() - began) * 1000)
            if selected == eos:
                ended = True
                break
            history.append(selected)
        del session, hidden, first_cache, previous, result, feed, scores
        gc.collect()
        translation = target.decode([reverse[i] for i in history if i != pad]).strip()
        if not has_arabic(translation):
            raise ValueError(f"No Arabic output for {text!r}: {translation!r}")
        results.append({"polish": text, "reference_arabic": reference, "output": translation,
                        "input_tokens": len(ids), "output_tokens": len(history), "eos": ended,
                        "encoder_ms": round((encoded_at - began) * 1000), "first_token_ms": first_token_ms,
                        "total_ms": round((time.perf_counter() - began) * 1000), "peak_rss_mib": round(rss_mib(), 2)})
    return {"platform": platform.platform(), "machine": platform.machine(), "ort": ort.__version__,
            "threads": 2, "baseline_peak_rss_mib": round(baseline, 2), "peak_rss_mib": round(rss_mib(), 2),
            "peak_minus_baseline_mib": round(max(0, rss_mib() - baseline), 2),
            "median_total_ms": statistics.median(r["total_ms"] for r in results),
            "samples": results}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    parser.add_argument("report", type=Path)
    args = parser.parse_args()
    write_json(args.report, benchmark(args.folder))