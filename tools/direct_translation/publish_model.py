"""Publish the already tested Phase 5 model, never an APK or an arbitrary artifact."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile

TAG = "model-pl-ar-v1"
ARTIFACT = "MN-StreamX-Direct-PL-AR-Model"
ASSET = ARTIFACT + ".zip"
PACKED_BYTES = 239282134
PACKED_SHA = "sha256:3e723e421b8a7a2c3b9cb94bb1121418b338b073df9c7c27ec1d4be6df7c594c"
EXPECTED = {
    'LICENSE': (11358, 'cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30'),
    'NOTICE': (200, '4900d79b8165a12287dba86664e319ab36c903a2a72a68b43c70f675f596f215'),
    'UPSTREAM-README.md': (2225, '180e94a3eb1d7c50f9e15be4ec8eb33ab262339c6b261a8afd276c2ca47df663'),
    'config.json': (1146, 'c8fddaa0c1a3582d6557b6db3ec4787c656381499fb2085789bac846557cfe89'),
    'decoder_model.onnx': (92922265, 'faf3ef80b5581d0eed1f14b9786834bb149650c4631642451a9d0bc5d4ea3a4d'),
    'decoder_with_past_model.onnx': (89672140, '2f8f590f4f10c8fe1039d9ed5db834e0e60e8e2a437cceb99aa711c72f433ab4'),
    'encoder_model.onnx': (52761711, 'b9c874f183529bc53b5a3e7839b425b353a05d0e46a7acff3bb824ab2a54d29f'),
    'manifest.json': (1985, 'a765413f19dea23e856ff62c13ef81a8f511aa16a7da1b7c5836aff936eb91a6'),
    'source.spm': (813819, 'aa7414850c3196a1a2f4d07b4ce7e5bcfe39d56b82447e7e3a41e1c661979203'),
    'target.spm': (896962, 'b518864afe9d275d6c6901d80876edcebdabf5dd782df642dd4286e01b53aab2'),
    'tokenizer_config.json': (44, '355d27f5bf218b8f52fb107b3b5b98e9f24accbc5686e6121510257a3102db20'),
    'vocab.json': (2197005, '37cf08e2dbc58748d19312c2982024ea51551be014eb47756dea5c8e0c91707a'),
}


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def verify_folder(folder, expected=EXPECTED):
    entries = {p.name: p for p in folder.iterdir()}
    if entries.keys() != expected.keys():
        raise ValueError("Wrong model file set")
    for name, (size, sha) in expected.items():
        path = entries[name]
        if path.is_symlink() or not path.is_file() or path.stat().st_size != size or digest(path) != sha:
            raise ValueError("Model pin mismatch: " + name)


def pack(folder, target, expected=EXPECTED):
    verify_folder(folder, expected)
    with zipfile.ZipFile(target, "w", compression=zipfile.ZIP_STORED) as archive:
        for name in sorted(expected):
            info = zipfile.ZipInfo(name, date_time=(2026, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_STORED
            with (folder / name).open("rb") as source, archive.open(info, "w") as output:
                shutil.copyfileobj(source, output, length=65536)
    return target.stat().st_size, "sha256:" + digest(target)


def gh(*args, payload=None):
    cmd = ["gh", *args]
    if payload is not None:
        cmd += ["--input", "-"]
    result = subprocess.run(cmd, input=json.dumps(payload) if payload is not None else None,
                            text=True, capture_output=True, check=False)
    if result.returncode:
        raise RuntimeError("GitHub operation failed: " + " ".join(args[:2]) + ". Check permissions or artifact availability.")
    return json.loads(result.stdout) if args[0] == "api" or args[:2] == ("run", "view") else None


def select_artifacts(pages):
    rows = [a for page in pages for a in page.get("artifacts", [])]
    return sorted((a for a in rows if a.get("name") == ARTIFACT and not a.get("expired", True)
                   and (a.get("workflow_run") or {}).get("head_branch") == "main"
                   and 0 < a.get("size_in_bytes", 0) <= 260 * 1048576),
                  key=lambda a: a["id"], reverse=True)


def verify_release(release, size, sha):
    assets = release.get("assets", [])
    if release.get("tag_name") != TAG or not release.get("prerelease") or len(assets) != 1:
        raise ValueError("Unexpected model release; APK releases are never changed")
    asset = assets[0]
    if (asset.get("name"), asset.get("size"), asset.get("digest"), asset.get("state")) != (ASSET, size, sha, "uploaded"):
        raise ValueError("Release asset integrity mismatch")


def publish(repository, commit):
    info = gh("api", f"repos/{repository}")
    if info.get("visibility") != "public" or info.get("private"):
        raise ValueError("Public downloads require a public repository. Visibility was not changed.")
    pages = gh("api", "--paginate", "--slurp", f"repos/{repository}/releases?per_page=100")
    existing = next((r for page in pages for r in page if r.get("tag_name") == TAG), None)
    if existing is not None and not existing.get("draft"):
        # Never overwrite an already published model. The app verifies the pinned inner files too.
        verify_release(existing, PACKED_BYTES, PACKED_SHA)
        print("Model release already exists; no files or releases were changed.")
        return
    pages = gh("api", "--paginate", "--slurp", f"repos/{repository}/actions/artifacts?name={ARTIFACT}&per_page=100")
    with tempfile.TemporaryDirectory() as temporary:
        work = Path(temporary)
        folder = work / "model"
        target = work / ASSET
        selected = False
        for artifact in select_artifacts(pages)[:10]:
            run_id = str(artifact["workflow_run"]["id"])
            run = gh("run", "view", run_id, "--repo", repository, "--json", "conclusion,workflowName,headBranch")
            if run.get("conclusion") != "success" or run.get("workflowName") != "Direct Translation PL-AR Lab" or run.get("headBranch") != "main":
                continue
            shutil.rmtree(folder, ignore_errors=True)
            folder.mkdir()
            gh("run", "download", run_id, "--repo", repository, "--name", ARTIFACT, "--dir", str(folder))
            try:
                size, sha = pack(folder, target)
                if (size, sha) != (PACKED_BYTES, PACKED_SHA):
                    raise ValueError("Canonical ZIP digest mismatch")
            except ValueError as error:
                print(f"Run {run_id} rejected: {error}")
                continue
            print(f"Verified original Phase 5 artifact from run {run_id}.")
            selected = True
            break
        if not selected:
            raise ValueError("No unexpired matching Phase 5 artifact found; do not substitute a different model.")
        if existing is None:
            existing = gh("api", "--method", "POST", f"repos/{repository}/releases", payload={
                "tag_name": TAG, "target_commitish": commit, "name": "MN StreamX model PL-AR v1 (experimental)",
                "body": "Direct Polish-Arabic INT8 model. Helsinki-NLP/opus-mt-pl-ar, Apache-2.0; converted to ONNX and quantized by MN StreamX. LICENSE, NOTICE and upstream README are in the archive. Experimental Android diagnostic only; not an APK.",
                "draft": True, "prerelease": True, "make_latest": "false"})
        if not existing.get("draft") or not existing.get("prerelease"):
            raise ValueError("Refusing to alter non-model release")
        gh("release", "upload", TAG, str(target), "--repo", repository, "--clobber")
        endpoint = f"repos/{repository}/releases/{existing['id']}"
        verify_release(gh("api", endpoint), size, sha)
        published = gh("api", "--method", "PATCH", endpoint,
                       payload={"draft": False, "prerelease": True, "make_latest": "false"})
        verify_release(published, size, sha)
        if published.get("draft"):
            raise ValueError("Model still a draft")
        print("Model available for in-app HTTPS download; latest APK release unchanged.")


if __name__ == "__main__":
    publish(os.environ["GITHUB_REPOSITORY"], os.environ["GITHUB_SHA"])