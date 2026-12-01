import json
from pathlib import Path
import tempfile
import unittest

from prepare_pl_ar import PREFIX, digest, make_manifest, validate_metadata
from benchmark_pl_ar import banned_tokens, has_arabic


class ToolingTest(unittest.TestCase):
    def test_digest_and_manifest(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "weights").write_bytes(b"abc")
            (root / "manifest.json").write_text("old", encoding="utf-8")
            manifest = make_manifest(root)
            self.assertEqual(manifest["total_bytes"], 3)
            self.assertEqual(manifest["assets"][0]["sha256"],
                             "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
            self.assertTrue(manifest["experimental"])
            self.assertEqual(manifest["assets"][0]["sha256"], digest(root / "weights"))

    def test_target_language_token(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            cfg = {"model_type": "marian", "vocab_size": 1000, "eos_token_id": 0,
                   "pad_token_id": 999, "decoder_start_token_id": 999}
            vocab = {"</s>": 0, "<unk>": 1, PREFIX: 2}
            vocab.update({f"piece{i}": i for i in range(3, 1000)})
            (root / "config.json").write_text(json.dumps(cfg), encoding="utf-8")
            for name in ("source.spm", "target.spm"):
                (root / name).write_bytes(b"dummy")
            (root / "vocab.json").write_text(json.dumps(vocab), encoding="utf-8")
            self.assertEqual(validate_metadata(root), cfg)
            vocab["wrong"] = vocab.pop(PREFIX)
            (root / "vocab.json").write_text(json.dumps(vocab), encoding="utf-8")
            with self.assertRaises(ValueError):
                validate_metadata(root)

    def test_bounded_greedy_rules(self):
        self.assertEqual(banned_tokens([3, 4, 5, 3, 4], 0, 1), {0, 1, 5})
        self.assertIn(7, banned_tokens([7, 7, 7], 0, 1))
        self.assertEqual(banned_tokens([], 0, 1), {0, 1})

    def test_arabic_smoke(self):
        self.assertTrue(has_arabic("مرحباً"))
        self.assertFalse(has_arabic("Dzień dobry 123"))
        self.assertFalse(has_arabic("١٢٣،"))


if __name__ == "__main__":
    unittest.main()