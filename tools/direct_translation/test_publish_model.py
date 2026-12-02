import hashlib
from pathlib import Path
import tempfile
import unittest
import zipfile

from publish_model import ARTIFACT, ASSET, TAG, pack, select_artifacts, verify_folder, verify_release


class PublishModelTest(unittest.TestCase):
    def test_pins_and_deterministic_zip(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            folder = root / "model"
            folder.mkdir()
            (folder / "a").write_bytes(b"abc")
            pins = {"a": (3, hashlib.sha256(b"abc").hexdigest())}
            first = pack(folder, root / "one.zip", pins)
            second = pack(folder, root / "two.zip", pins)
            self.assertEqual(first, second)
            with zipfile.ZipFile(root / "one.zip") as z:
                self.assertEqual(z.read("a"), b"abc")
            (folder / "a").write_bytes(b"xyz")
            with self.assertRaises(ValueError):
                verify_folder(folder, pins)

    def test_reject_extra_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            (folder / "unknown").touch()
            with self.assertRaises(ValueError):
                verify_folder(folder, {})

    def test_artifact_selection(self):
        def item(i, name=ARTIFACT, expired=False, branch="main"):
            return dict(id=i, name=name, expired=expired, size_in_bytes=10, workflow_run={"head_branch": branch})
        rows = [item(1), item(3), item(4, expired=True), item(5, name="APK"), item(6, branch="dev")]
        self.assertEqual([x["id"] for x in select_artifacts([{"artifacts": rows}])], [3, 1])

    def test_only_model_prerelease(self):
        release = {"tag_name": TAG, "prerelease": True, "assets": [{"name": ASSET, "size": 1, "digest": "sha256:a", "state": "uploaded"}]}
        verify_release(release, 1, "sha256:a")
        with self.assertRaises(ValueError):
            verify_release({**release, "prerelease": False}, 1, "sha256:a")
        with self.assertRaises(ValueError):
            verify_release(release, 2, "sha256:a")