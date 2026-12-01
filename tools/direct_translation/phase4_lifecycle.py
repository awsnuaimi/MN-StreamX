"""Host-only lifecycle benchmark: bounded groups, no concurrent inference."""
import argparse
from dataclasses import dataclass, replace, asdict
import json
from pathlib import Path
import platform
import statistics
import time

from benchmark_pl_ar import (SAMPLES, EXTRA_SAMPLES, MERGED_GRAPH, banned_tokens,
                             dummy_cache_shape, has_arabic, memory_snapshot)
from phase3_profiles import BASE, release_memory, session_options
from prepare_pl_ar import GRAPHS, PREFIX, validate_metadata, write_json


@dataclass(frozen=True)
class Policy:
    group: int = 1
    prepacking: bool = True
    cleanup: str = "stage-gc"
    merged: bool = False
    keep_decoder: bool = False


POLICIES = {
    "baseline": Policy(),
    "no-prepack": Policy(prepacking=False),
    "no-prepack-group-gc": Policy(prepacking=False, cleanup="group-gc"),
    "no-prepack-group-trim": Policy(prepacking=False, cleanup="group-trim"),
    "split-group3": Policy(group=3, prepacking=False, cleanup="group-gc"),
    "split-group6": Policy(group=6, prepacking=False, cleanup="group-gc"),
    "merged-group3": Policy(group=3, prepacking=False, cleanup="group-gc", merged=True),
    "merged-group6": Policy(group=6, prepacking=False, cleanup="group-gc", merged=True),
    "merged-warm3": Policy(group=3, prepacking=False, cleanup="group-gc", merged=True, keep_decoder=True),
}


def groups(items, limit):
    if not 1 <= limit <= 6:
        raise ValueError("Invalid group limit")
    for i in range(0, len(items), limit):
        yield items[i:i + limit]


class Engine:
    def __init__(self, folder, policy):
        import numpy as np
        import onnxruntime as ort
        import sentencepiece as spm
        self.np, self.ort, self.folder, self.policy = np, ort, folder, policy
        self.cfg = validate_metadata(folder)
        self.vocab = json.loads((folder / "vocab.json").read_text(encoding="utf-8"))
        self.reverse = {v: k for k, v in self.vocab.items()}
        self.source = spm.SentencePieceProcessor(model_file=str(folder / "source.spm"))
        self.target = spm.SentencePieceProcessor(model_file=str(folder / "target.spm"))
        self.start, self.eos, self.pad = (self.cfg[k] for k in
            ("decoder_start_token_id", "eos_token_id", "pad_token_id"))
        self.profile = replace(BASE, prepacking=policy.prepacking)
        self.options = session_options(ort, self.profile)
        self.warm = None

    def load(self, graph):
        return self.ort.InferenceSession(str(self.folder / graph), sess_options=self.options,
                                         providers=["CPUExecutionProvider"])

    @staticmethod
    def outputs(session, feed):
        names = {i.name for i in session.get_inputs()}
        if names - feed.keys():
            raise ValueError(f"Missing inputs: {names - feed.keys()}")
        return dict(zip((i.name for i in session.get_outputs()),
                        session.run(None, {k: v for k, v in feed.items() if k in names})))

    def encode(self, session, text):
        np = self.np
        ids = [self.vocab[PREFIX]] + [self.vocab.get(p, self.vocab["<unk>"])
              for p in self.source.encode(text, out_type=str)] + [self.eos]
        if len(ids) > 192:
            raise ValueError("Input too long")
        mask = np.ones((1, len(ids)), dtype=np.int64)
        hidden = self.outputs(session, {"input_ids": np.array([ids], dtype=np.int64),
                                        "attention_mask": mask})["last_hidden_state"]
        return {"mask": mask, "hidden": hidden, "history": [], "first": {}, "past": {},
                "limit": min(48, max(16, 2 * len(ids) + 12)), "ended": False}

    def step(self, session, state, first):
        np = self.np
        history = state["history"]
        feed = {"input_ids": np.array([[history[-1] if history else self.start]], dtype=np.int64),
                "encoder_attention_mask": state["mask"], "encoder_hidden_states": state["hidden"]}
        if self.policy.merged:
            feed["use_cache_branch"] = np.array([not first], dtype=np.bool_)
        for inp in session.get_inputs():
            if inp.name.startswith("past_key_values."):
                if first and self.policy.merged:
                    if inp.type != "tensor(float)":
                        raise ValueError(f"Unsupported cache type: {inp.type}")
                    feed[inp.name] = np.zeros(dummy_cache_shape(self.cfg), dtype=np.float32)
                else:
                    owner = state["first"] if ".encoder." in inp.name else state["past"]
                    feed[inp.name] = owner[inp.name.replace("past_key_values.", "present.", 1)]
        result = self.outputs(session, feed)
        if first:
            state["first"] = {k: v for k, v in result.items() if k.startswith("present.") and ".encoder." in k}
        state["past"] = {k: v for k, v in result.items() if k.startswith("present.") and ".decoder." in k}
        scores = result["logits"][0, -1].copy()
        if len(scores) != self.cfg["vocab_size"] or not np.isfinite(scores).all():
            raise ValueError("Unexpected decoder scores")
        scores[list(banned_tokens(history, self.pad, self.start))] = -np.inf
        token = int(np.argmax(scores))
        if token == self.eos:
            state["ended"] = True
        else:
            history.append(token)

    def finish(self, state):
        text = self.target.decode([self.reverse[i] for i in state["history"] if i != self.pad]).strip()
        if not state["ended"] or not has_arabic(text):
            raise ValueError("Incomplete or non-Arabic translation")
        return text

    def cleanup(self, stage):
        mode = self.policy.cleanup
        if mode == "stage-gc" or (stage == "group" and mode in ("group-gc", "group-trim")):
            release_memory(replace(self.profile, trim=mode == "group-trim"))

    def close(self):
        self.warm = None
        self.cleanup("group")


def translate_group(engine, items, clock=time.perf_counter, snapshot=memory_snapshot):
    """Reuse a graph across independent sentences, never concatenate their text."""
    if not items or len(items) > engine.policy.group:
        raise ValueError("Group exceeds policy")
    began = clock()
    timing = dict(load_ms=0., inference_ms=0., cleanup_ms=0., loads=0)
    stage_rss = {}

    def mark(name):
        stage_rss[name] = snapshot()["rss_mib"]

    def timed(key, fn, *args):
        t = clock()
        try:
            return fn(*args)
        finally:
            timing[key] += (clock() - t) * 1000

    def load(graph):
        timing["loads"] += 1
        session = timed("load_ms", engine.load, graph)
        mark(graph + "-loaded")
        return session

    def cleanup(stage):
        timed("cleanup_ms", engine.cleanup, stage)
        mark(stage + "-released")

    encoder = load(GRAPHS[0])
    states = [timed("inference_ms", engine.encode, encoder, item[1]) for item in items]
    del encoder
    cleanup("encoder")
    if engine.policy.merged and engine.warm is not None:
        decoder = engine.warm
    else:
        decoder = load(MERGED_GRAPH if engine.policy.merged else GRAPHS[1])
        if engine.policy.keep_decoder:
            engine.warm = decoder
    for state in states:
        timed("inference_ms", engine.step, decoder, state, True)
    if not engine.policy.merged:
        del decoder
        cleanup("first-decoder")
        decoder = load(GRAPHS[2]) if any(not s["ended"] for s in states) else None
    rows = []
    for item, state in zip(items, states):
        for _ in range(1, state["limit"]):
            if state["ended"]:
                break
            timed("inference_ms", engine.step, decoder, state, False)
        output = engine.finish(state)
        rows.append({"round": item[0], "polish": item[1], "output": output, "eos": True,
                     "ready_ms": round((clock() - began) * 1000, 3)})
        state.clear()
    del decoder, states
    cleanup("group")
    final = snapshot()
    elapsed = (clock() - began) * 1000
    return {"size": len(items), "elapsed_ms": round(elapsed, 3), **timing,
            "released_rss_mib": final["rss_mib"], "stage_rss_mib": stage_rss,
            "samples": rows}


def run(folder, policy_name, rounds):
    if not 1 <= rounds <= 20:
        raise ValueError("Invalid rounds")
    policy = POLICIES[policy_name]
    engine = Engine(folder, policy)
    baseline = memory_snapshot()
    cases = [(r, text) for r in range(1, rounds + 1) for text, _ in SAMPLES + EXTRA_SAMPLES]
    results = []
    try:
        for group in groups(cases, policy.group):
            results.append(translate_group(engine, group))
    finally:
        engine.close()
    final = memory_snapshot()
    return {"policy": policy_name, "settings": asdict(policy), "machine": platform.machine(),
            "platform": platform.platform(), "ort": engine.ort.__version__, "rounds": rounds,
            "baseline_rss_mib": baseline["rss_mib"], "peak_rss_mib": final["hwm_mib"],
            "final_rss_mib": final["rss_mib"], "groups": results}


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("folder", type=Path)
    p.add_argument("report", type=Path)
    p.add_argument("--policy", choices=POLICIES, required=True)
    p.add_argument("--rounds", type=int, required=True)
    args = p.parse_args()
    write_json(args.report, run(args.folder, args.policy, args.rounds))