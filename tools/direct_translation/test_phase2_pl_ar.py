import copy
import unittest
from benchmark_pl_ar import (SAMPLES, EXTRA_SAMPLES, parse_proc_status,
                             memory_snapshot, dummy_cache_shape)
from phase2_pl_ar import compare, ROUNDS


def report():
    return {"machine": "x86_64", "ort": "1.23.2", "threads": 2,
            "rounds": ROUNDS, "case_count": len(SAMPLES + EXTRA_SAMPLES),
            "memory_method": "linux-proc-status-v1", "baseline_rss_mib": 40,
            "peak_rss_mib": 230, "median_total_ms": 300,
            "samples": [{"round": n, "polish": text, "output": ref, "eos": True}
                        for n in range(1, ROUNDS + 1) for text, ref in SAMPLES + EXTRA_SAMPLES]}


class Phase2Test(unittest.TestCase):
    def test_parse_linux_memory(self):
        self.assertEqual(parse_proc_status("Name: python\nVmRSS: 4096 kB\nVmHWM: 8192 kB\n"),
                         {"VmRSS": 4, "VmHWM": 8})
        with self.assertRaises(ValueError):
            parse_proc_status("VmRSS: 4096 kB\n")

    def test_live_linux_memory(self):
        snap = memory_snapshot()
        self.assertGreater(snap["rss_mib"], 0)
        self.assertGreaterEqual(snap["hwm_mib"], snap["rss_mib"])

    def test_cache_dimensions(self):
        self.assertEqual(dummy_cache_shape({"decoder_attention_heads": 8, "d_model": 512}), (1, 8, 1, 64))
        with self.assertRaises(ValueError):
            dummy_cache_shape({"decoder_attention_heads": 7, "d_model": 512})

    def test_accept_smaller_identical_candidate(self):
        baseline = report()
        merged = copy.deepcopy(baseline)
        merged.update(peak_rss_mib=220, median_total_ms=250)
        self.assertTrue(compare(baseline, merged, 230, 150)["accepted_for_host_experiments"])

    def test_reject_memory_latency_and_size_regressions(self):
        baseline = report()
        for key, value in (("peak_rss_mib", 236), ("median_total_ms", 316)):
            with self.subTest(key=key):
                merged = dict(baseline, **{key: value})
                self.assertFalse(compare(baseline, merged, 230, 150)["accepted_for_host_experiments"])
        self.assertFalse(compare(baseline, baseline, 230, 230)["accepted_for_host_experiments"])

    def test_reject_changed_translation(self):
        baseline = report()
        merged = copy.deepcopy(baseline)
        merged["samples"][0]["output"] = "نص مختلف"
        self.assertFalse(compare(baseline, merged, 230, 150)["checks"]["identical_output"])

    def test_reject_incomplete_or_reordered_samples(self):
        baseline = report()
        for action in ("missing", "eos", "reordered"):
            merged = copy.deepcopy(baseline)
            if action == "missing":
                merged["samples"].pop()
            elif action == "eos":
                merged["samples"][0]["eos"] = False
            else:
                merged["samples"].reverse()
            self.assertFalse(compare(baseline, merged, 230, 150)["checks"]["complete_samples"])

    def test_reject_invalid_measurement_or_different_settings(self):
        baseline = report()
        for key, value in (("memory_method", "legacy"), ("baseline_rss_mib", 300), ("threads", 4)):
            merged = dict(baseline, **{key: value})
            self.assertFalse(compare(baseline, merged, 230, 150)["accepted_for_host_experiments"])


if __name__ == "__main__":
    unittest.main()