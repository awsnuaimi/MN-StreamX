"""Pure tooling tests; no download or ONNX dependency required."""
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from benchmark_pl_ar import SAMPLES, EXTRA_SAMPLES
from phase3_profiles import BASE, PROFILES, profile_metadata, release_memory, session_options
from phase3_pl_ar import compare, p95, summarize, SCREEN_ROUNDS, STRESS_ROUNDS, run


def report(name="baseline", rounds=SCREEN_ROUNDS, peak=500, latency=350, released=350):
    p = PROFILES[name]
    return {"runtime_profile": profile_metadata(name, p), "memory_method": "linux-proc-status-v1",
            "decoder_layout": "merged" if p.merged else "split", "threads": p.threads,
            "machine": "x86_64", "ort": "1.23.2", "platform": "Linux", "rounds": rounds,
            "case_count": len(SAMPLES + EXTRA_SAMPLES), "baseline_rss_mib": 90,
            "peak_rss_mib": peak, "final_rss_mib": released,
            "samples": [{"round": r, "polish": pl, "output": ar, "eos": True,
                         "released_rss_mib": released, "total_ms": latency, "first_token_ms": latency - 20}
                        for r in range(1, rounds + 1) for pl, ar in SAMPLES + EXTRA_SAMPLES]}


class FakeOptions:
    def __init__(self):
        self.entries = {}

    def add_session_config_entry(self, key, value):
        self.entries[key] = value


class Phase3Test(unittest.TestCase):
    def test_baseline_options_unchanged(self):
        ort = SimpleNamespace(SessionOptions=FakeOptions, ExecutionMode=SimpleNamespace(ORT_SEQUENTIAL=0),
                              GraphOptimizationLevel=SimpleNamespace(ORT_ENABLE_BASIC=1))
        opt = session_options(ort, BASE)
        self.assertEqual(opt.intra_op_num_threads, 2)
        self.assertFalse(opt.enable_cpu_mem_arena)
        self.assertFalse(opt.enable_mem_pattern)
        self.assertEqual(opt.entries, {})

    def test_prepack_option(self):
        ort = SimpleNamespace(SessionOptions=FakeOptions, ExecutionMode=SimpleNamespace(ORT_SEQUENTIAL=0),
                              GraphOptimizationLevel=SimpleNamespace(ORT_ENABLE_BASIC=1))
        opt = session_options(ort, PROFILES["trim-no-prepack"])
        self.assertEqual(opt.entries, {"session.disable_prepacking": "1"})

    def test_profile_matrix(self):
        self.assertEqual(len(PROFILES), 11)
        self.assertEqual(PROFILES["trim-one-thread"].threads, 1)
        self.assertTrue(PROFILES["trim-arena-pattern"].pattern)
        self.assertTrue(PROFILES["merged-trim"].merged)

    def test_trim_is_host_only(self):
        with patch("phase3_profiles.platform.system", return_value="Android"):
            with self.assertRaises(RuntimeError):
                release_memory(PROFILES["trim"])
        with patch("phase3_profiles.ctypes.CDLL") as lib:
            release_memory(BASE)
            lib.assert_not_called()

    def test_p95_nearest_rank(self):
        self.assertEqual(p95(list(range(1, 21))), 19)
        with self.assertRaises(ValueError):
            p95([])

    def test_accept_improved_profile(self):
        base = report()
        candidate = report("trim", peak=280, latency=340, released=100)
        result = compare(base, candidate, summarize(base, 2, "baseline"), summarize(candidate, 2, "trim"))
        self.assertTrue(result["eligible"])
        self.assertTrue(result["target_met"])

    def test_target_is_separate_from_acceptance(self):
        base = report()
        candidate = report("trim", peak=400, released=150)
        result = compare(base, candidate, summarize(base, 2, "baseline"), summarize(candidate, 2, "trim"))
        self.assertTrue(result["eligible"])
        self.assertFalse(result["target_met"])

    def test_reject_latency_memory_or_output_regression(self):
        base = report()
        for candidate in (report("trim", peak=495), report("trim", peak=400, latency=400)):
            self.assertFalse(compare(base, candidate, summarize(base, 2, "baseline"),
                                     summarize(candidate, 2, "trim"))["eligible"])
        changed = report("trim", peak=400)
        changed["samples"][0]["output"] = "مختلف"
        self.assertFalse(compare(base, changed, summarize(base, 2, "baseline"),
                                 summarize(changed, 2, "trim"))["eligible"])

    def test_reject_tail_latency(self):
        base, candidate = report(), report("trim", peak=400)
        for sample in candidate["samples"][-2:]:
            sample["total_ms"] = 900
        self.assertFalse(compare(base, candidate, summarize(base, 2, "baseline"),
                                 summarize(candidate, 2, "trim"))["checks"]["p95_latency"])

    def test_reject_incomplete_reordered_or_invalid(self):
        for mode in ("eos", "order", "peak", "profile", "nan"):
            candidate = report("trim", peak=400)
            if mode == "eos":
                candidate["samples"][0]["eos"] = False
            elif mode == "order":
                candidate["samples"].reverse()
            elif mode == "peak":
                candidate["peak_rss_mib"] = 50
            elif mode == "profile":
                candidate["runtime_profile"]["trim"] = False
            else:
                candidate["samples"][0]["total_ms"] = float("nan")
            with self.subTest(mode=mode), self.assertRaises(ValueError):
                summarize(candidate, 2, "trim")

    def test_stress_detects_retained_growth(self):
        base = report(rounds=STRESS_ROUNDS)
        candidate = report("trim", rounds=STRESS_ROUNDS, peak=400, released=100)
        for sample in candidate["samples"][-12:]:
            sample["released_rss_mib"] = 150
        result = compare(base, candidate, summarize(base, STRESS_ROUNDS, "baseline"),
                         summarize(candidate, STRESS_ROUNDS, "trim"), stress=True)
        self.assertFalse(result["checks"]["retained_growth"])
        self.assertFalse(result["eligible"])

    def test_stress_accepts_stable_240_samples(self):
        base = report(rounds=STRESS_ROUNDS)
        candidate = report("trim", rounds=STRESS_ROUNDS, peak=280, released=100)
        summary = summarize(candidate, STRESS_ROUNDS, "trim")
        self.assertEqual(summary["samples"], 240)
        self.assertTrue(compare(base, candidate, summarize(base, STRESS_ROUNDS, "baseline"),
                                summary, stress=True)["eligible"])

    def test_orchestrator_rechecks_best_profile_under_stress(self):
        def fake_worker(root, folder, name, rounds, stage):
            if name == "trim":
                return report(name, rounds, peak=280, released=100)
            return report(name, rounds)
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / "candidate").mkdir()
            (root / "merged-experiment").mkdir()
            with patch("phase3_pl_ar.worker", side_effect=fake_worker), patch("builtins.print"):
                run(root)
            result = json.loads((root / "phase3-report.json").read_text())
            self.assertEqual(result["recommended_host_profile"], "trim")
            self.assertEqual(result["stress"]["trim"]["samples"], 240)
            self.assertTrue(result["target_met"])
            self.assertFalse(result["android_validated"])

    def test_orchestrator_rejects_stress_regression(self):
        def fake_worker(root, folder, name, rounds, stage):
            if name == "trim" and stage == "screen":
                return report(name, rounds, peak=280, released=100)
            return report(name, rounds)
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / "candidate").mkdir()
            (root / "merged-experiment").mkdir()
            with patch("phase3_pl_ar.worker", side_effect=fake_worker), patch("builtins.print"):
                run(root)
            result = json.loads((root / "phase3-report.json").read_text())
            self.assertIsNone(result["recommended_host_profile"])
            self.assertEqual(result["status"], "no-host-improvement-accepted")


if __name__ == "__main__":
    unittest.main()