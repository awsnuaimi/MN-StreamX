"""Host regression checks for the pinned Marian alignment patch and native reader."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
CPP = ROOT / 'app/src/main/cpp'
PATCH = CPP / 'BergamotBinaryPatch.cmake'

# Exact source anchors from the pinned Marian reader. No models or downloads are needed.
SOURCE = '''uint64_t binaryFileVersion = *get<uint64_t>(current);
uint64_t numHeaders = *get<uint64_t>(current);
const Header* headers = get<Header>(current, numHeaders);
    const int* arr = get<int>(current, len);            // read shape
    totalBytesLoaded += len * sizeof(int);              // Account for shape bytes
    std::copy(arr, arr + len, items[i].shape.begin());  // copy to Item::shape
uint64_t offset = *get<uint64_t>(current);
'''


class BergamotBinaryAlignmentTest(unittest.TestCase):
    def apply_patch(self, directory):
        root = Path(directory)
        source = root / 'marian'
        path = source / 'src/common/binary.cpp'
        path.parent.mkdir(parents=True, exist_ok=True)
        script = root / 'patch.cmake'
        script.write_text(f'include("{PATCH.as_posix()}")\n'
                          f'mnx_patch_bergamot_binary("{source.as_posix()}")\n')
        result = subprocess.run(['cmake', '-P', str(script)], capture_output=True, text=True)
        return path, result

    def test_native_reader_preserves_values_at_every_byte_offset_under_ubsan(self):
        with tempfile.TemporaryDirectory() as directory:
            binary = Path(directory) / 'reader-test'
            command = [os.environ.get('CXX', 'c++'), '-std=c++17', '-O2', '-g',
                       '-Wall', '-Wextra', '-Werror', '-fsanitize=undefined',
                       '-fno-sanitize-recover=all', '-I', str(CPP),
                       str(ROOT / 'tools/native/bergamot_binary_read_test.cpp'), '-o', str(binary)]
            built = subprocess.run(command, capture_output=True, text=True)
            self.assertEqual(built.returncode, 0, built.stdout + built.stderr)
            ran = subprocess.run([str(binary)], capture_output=True, text=True)
            self.assertEqual(ran.returncode, 0, ran.stdout + ran.stderr)
            self.assertIn('PASS:', ran.stdout)

    def test_pinned_source_patch_is_idempotent(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'marian/src/common/binary.cpp'
            path.parent.mkdir(parents=True)
            path.write_text(SOURCE)
            _, first = self.apply_patch(directory)
            self.assertEqual(first.returncode, 0, first.stdout + first.stderr)
            patched = path.read_bytes()
            _, second = self.apply_patch(directory)
            self.assertEqual(second.returncode, 0, second.stdout + second.stderr)
            self.assertEqual(path.read_bytes(), patched)
            text = patched.decode()
            self.assertNotIn('*get<uint64_t>', text)
            self.assertNotIn('get<Header>', text)
            self.assertNotIn('get<int>', text)
            self.assertIn('readBinaryArray<Header>', text)
            self.assertIn('items[i].shape.data()', text)
            self.assertEqual(text.count('MNX_BINARY_ALIGNMENT_V1'), 1)

    def test_unknown_upstream_version_fails_before_writing(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'marian/src/common/binary.cpp'
            path.parent.mkdir(parents=True)
            path.write_text('unknown upstream reader\n')
            before = path.read_bytes()
            _, result = self.apply_patch(directory)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('Pinned Marian binary version reader changed', result.stderr)
            self.assertEqual(path.read_bytes(), before)

    def test_partial_match_fails_before_writing(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'marian/src/common/binary.cpp'
            path.parent.mkdir(parents=True)
            before = SOURCE.replace('uint64_t offset = *get<uint64_t>(current);', '')
            path.write_text(before)
            _, result = self.apply_patch(directory)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('Pinned Marian binary padding reader changed', result.stderr)
            self.assertEqual(path.read_text(), before)

    def test_header_is_refreshed_for_an_already_patched_source(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'marian/src/common/binary.cpp'
            path.parent.mkdir(parents=True)
            path.write_text(SOURCE)
            _, result = self.apply_patch(directory)
            self.assertEqual(result.returncode, 0, result.stderr)
            header = path.parent / 'mnx_binary_read.h'
            header.write_text('stale header\n')
            _, result = self.apply_patch(directory)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(header.read_bytes(), (CPP / 'BergamotBinaryRead.h').read_bytes())


if __name__ == '__main__':
    unittest.main()