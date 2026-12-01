"""Host-only, serial ONNX benchmark with the application's bounded greedy decoder."""
import argparse
import json
from pathlib import Path
from dataclasses import replace
import platform
import statistics
import time
import unicodedata

from prepare_pl_ar import GRAPHS, PREFIX, validate_metadata, write_json
from phase3_profiles import BASE, PROFILES, profile_metadata, release_memory, session_options

SAMPLES = (
    ("Dzień dobry, jak się masz?", "صباح الخير، كيف حالك؟"),
    ("Dzisiaj będzie padał deszcz.", "ستهطل الأمطار اليوم."),
    ("Nie wiem, co się stało.", "لا أعرف ما الذي حدث."),
    ("Pociąg odjeżdża za pięć minut.", "سيغادر القطار بعد خمس دقائق."),
    ("Proszę poczekać, zaraz wrócę.", "يرجى الانتظار، سأعود حالاً."),
    ("Wczoraj rozmawialiśmy o tym problemie, ale nadal nie znaleźliśmy rozwiązania.",
     "تحدثنا أمس عن هذه المشكلة، لكننا لم نجد حلاً بعد."),
)


MERGED_GRAPH = "decoder_model_merged.onnx"
EXTRA_SAMPLES = (
    ("Nie otwieraj drzwi, dopóki nie wrócę.", "لا تفتح الباب حتى أعود."),
    ("Czy możesz powtórzyć ostatnie zdanie?", "هل يمكنك تكرار الجملة الأخيرة؟"),
    ("Spotkamy się jutro o godzinie ósmej.", "سنلتقي غداً في الساعة الثامنة."),
    ("Nie kupiłem biletu, ponieważ pociąg był opóźniony.", "لم أشتر تذكرة لأن القطار تأخر."),
    ("To nie jest prawda. Musimy sprawdzić informacje.", "هذا غير صحيح. يجب أن نتحقق من المعلومات."),
    ("Jeśli masz czas, porozmawiajmy o tym po pracy.", "إذا كان لديك وقت فلنتحدث عن ذلك بعد العمل."),
)


def parse_proc_status(text):
    values = {}
    for line in text.splitlines():
        key, _, value = line.partition(":")
        if key in {"VmRSS", "VmHWM"}:
            amount, unit = value.split()
            if unit != "kB" or int(amount) <= 0:
                raise ValueError(f"Invalid memory reading: {line}")
            values[key] = int(amount) / 1024
    if set(values) != {"VmRSS", "VmHWM"}:
        raise ValueError("Missing Linux RSS/HWM counters")
    return values


def memory_snapshot():
    # Unlike getrusage after fork/exec, these counters describe the current mm.
    raw = parse_proc_status(Path("/proc/self/status").read_text(encoding="utf-8"))
    return {"rss_mib": round(raw["VmRSS"], 2),
            "hwm_mib": round(max(raw.values()), 2)}


def dummy_cache_shape(cfg):
    heads, width = cfg["decoder_attention_heads"], cfg["d_model"]
    if heads <= 0 or width <= 0 or width % heads:
        raise ValueError("Invalid Marian attention dimensions")
    return (1, heads, 1, width // heads)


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


def benchmark(folder, merged=False, rounds=1, extended=False, profile_name=None):
    import numpy as np
    import onnxruntime as ort
    import sentencepiece as spm

    profile = PROFILES[profile_name] if profile_name else replace(BASE, merged=merged)
    if profile_name and merged != profile.merged:
        raise ValueError("Profile and decoder layout disagree")
    cfg = validate_metadata(folder)
    vocab = json.loads((folder / "vocab.json").read_text(encoding="utf-8"))
    reverse = {value: key for key, value in vocab.items()}
    source = spm.SentencePieceProcessor(model_file=str(folder / "source.spm"))
    target = spm.SentencePieceProcessor(model_file=str(folder / "target.spm"))
    start, eos, pad = (cfg[k] for k in ("decoder_start_token_id", "eos_token_id", "pad_token_id"))
    baseline = memory_snapshot()
    phase_peaks = {}
    peak = baseline["hwm_mib"]

    def mark(phase):
        nonlocal peak
        snap = memory_snapshot()
        peak = max(peak, snap["hwm_mib"])
        phase_peaks[phase] = max(phase_peaks.get(phase, 0), snap["rss_mib"])
    results = []
    options = session_options(ort, profile)

    def load(name):
        return ort.InferenceSession(str(folder / name), sess_options=options, providers=["CPUExecutionProvider"])

    def outputs(session, feed):
        wanted = {item.name for item in session.get_inputs()}
        missing = wanted - feed.keys()
        if missing:
            raise ValueError(f"Missing graph inputs: {sorted(missing)}")
        return dict(zip((item.name for item in session.get_outputs()),
                        session.run(None, {k: v for k, v in feed.items() if k in wanted})))

    max_rounds = 20 if profile_name else 5
    if not 1 <= rounds <= max_rounds:
        raise ValueError(f"Rounds must be between 1 and {max_rounds}")
    cases = SAMPLES + EXTRA_SAMPLES if extended else SAMPLES
    for index, (text, reference) in enumerate(cases * rounds):
        began = time.perf_counter()
        ids = [vocab[PREFIX]] + [vocab.get(p, vocab["<unk>"]) for p in source.encode(text, out_type=str)] + [eos]
        if len(ids) > 192:
            raise ValueError("Input too long")
        mask = np.ones((1, len(ids)), dtype=np.int64)
        encoder = load(GRAPHS[0])
        mark("encoder_loaded")
        hidden = outputs(encoder, {"input_ids": np.array([ids], dtype=np.int64), "attention_mask": mask})["last_hidden_state"]
        mark("encoder_inferred")
        del encoder
        release_memory(profile)
        mark("encoder_released")
        encoded_at = time.perf_counter()
        session = load(MERGED_GRAPH if merged else GRAPHS[1])
        mark("decoder_loaded")
        first_cache = {}
        previous = {}
        history = []
        ended = False
        first_token_ms = None
        max_tokens = min(48, max(16, 2 * len(ids) + 12))
        for step in range(max_tokens):
            if step == 1 and not merged:
                del session
                release_memory(profile)
                session = load(GRAPHS[2])
                mark("decoder_with_past_loaded")
            feed = {"input_ids": np.array([[history[-1] if history else start]], dtype=np.int64),
                    "encoder_attention_mask": mask, "encoder_hidden_states": hidden}
            if merged:
                feed["use_cache_branch"] = np.array([step > 0], dtype=np.bool_)
            for inp in session.get_inputs():
                if inp.name.startswith("past_key_values."):
                    if merged and step == 0:
                        if inp.type != "tensor(float)":
                            raise ValueError(f"Unsupported cache type: {inp.type}")
                        feed[inp.name] = np.zeros(dummy_cache_shape(cfg), dtype=np.float32)
                        continue
                    owner = first_cache if ".encoder." in inp.name else previous
                    present = inp.name.replace("past_key_values.", "present.", 1)
                    if present not in owner:
                        raise ValueError(f"Missing decoder cache: {present}")
                    feed[inp.name] = owner[present]
            result = outputs(session, feed)
            mark("decoder_inferred")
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
        release_memory(profile)
        mark("decoder_released")
        released = memory_snapshot()
        peak = max(peak, released["hwm_mib"])
        translation = target.decode([reverse[i] for i in history if i != pad]).strip()
        if not has_arabic(translation):
            raise ValueError(f"No Arabic output for {text!r}: {translation!r}")
        results.append({"round": index // len(cases) + 1, "polish": text, "reference_arabic": reference, "output": translation,
                        "input_tokens": len(ids), "output_tokens": len(history), "eos": ended,
                        "encoder_ms": round((encoded_at - began) * 1000), "first_token_ms": first_token_ms,
                        "total_ms": round((time.perf_counter() - began) * 1000), "peak_rss_mib": peak,
                        "released_rss_mib": released["rss_mib"]})
    final = memory_snapshot()
    peak = max(peak, final["hwm_mib"])
    return {"platform": platform.platform(), "machine": platform.machine(), "ort": ort.__version__,
            "threads": profile.threads, "runtime_profile": profile_metadata(profile_name or "legacy", profile),
            "decoder_layout": "merged" if merged else "split",
            "memory_method": "linux-proc-status-v1", "baseline_rss_mib": baseline["rss_mib"],
            "baseline_peak_rss_mib": baseline["hwm_mib"], "peak_rss_mib": peak,
            "peak_minus_baseline_mib": round(max(0, peak - baseline["rss_mib"]), 2),
            "phase_max_sampled_rss_mib": phase_peaks,
            "final_rss_mib": final["rss_mib"],
            "rounds": rounds, "case_count": len(cases),
            "median_total_ms": statistics.median(r["total_ms"] for r in results),
            "samples": results}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    parser.add_argument("report", type=Path)
    parser.add_argument("--merged", action="store_true")
    parser.add_argument("--rounds", type=int, default=1)
    parser.add_argument("--extended", action="store_true")
    parser.add_argument("--profile", choices=tuple(PROFILES))
    args = parser.parse_args()
    write_json(args.report, benchmark(args.folder, args.merged, args.rounds, args.extended, args.profile))