"""Exercise real fatal signals in child processes without an Android device."""
from pathlib import Path
import os
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class CaptionCrashCaptureTest(unittest.TestCase):
    def test_real_signals_and_existing_handler_are_preserved(self):
        with tempfile.TemporaryDirectory() as directory:
            binary = Path(directory) / 'capture-test'
            built = subprocess.run([os.environ.get('CXX', 'c++'), '-std=c++17', '-O2', '-g',
                '-Wall', '-Wextra', '-Werror', '-fsanitize=undefined', '-fno-sanitize-recover=all',
                '-I', str(ROOT / 'app/src/main/cpp'),
                str(ROOT / 'tools/native/caption_crash_capture_test.cpp'), '-ldl', '-o', str(binary)],
                capture_output=True, text=True)
            self.assertEqual(0, built.returncode, built.stdout + built.stderr)
            ran = subprocess.run([str(binary), directory], capture_output=True, text=True, timeout=20)
            self.assertEqual(0, ran.returncode, ran.stdout + ran.stderr)
            self.assertIn('PASS:', ran.stdout)
            self.assertEqual(168, (Path(directory) / 'default-7').stat().st_size)


if __name__ == '__main__':
    unittest.main()