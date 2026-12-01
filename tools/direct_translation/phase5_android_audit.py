"""Static Android preparation audit, never claims on-device validation."""
import argparse
from collections import Counter
from pathlib import Path
import re
import struct
import zipfile

from prepare_pl_ar import GRAPHS, digest, validate_metadata, write_json

ABI_ELF = {'armeabi-v7a': (1, 40), 'arm64-v8a': (2, 183)}


def elf_identity(header):
    if len(header) < 20 or header[:4] != b'\x7fELF' or header[5] != 1 or header[4] not in (1, 2):
        raise ValueError('Expected little-endian ELF')
    return header[4], struct.unpack_from('<H', header, 18)[0]


def audit_aar(path):
    results = {}
    with zipfile.ZipFile(path) as archive:
        names = set(archive.namelist())
        for abi, expected in ABI_ELF.items():
            libs = {}
            for lib in ('libonnxruntime.so', 'libonnxruntime4j_jni.so'):
                entry = f'jni/{abi}/{lib}'
                if entry not in names:
                    libs[lib] = {'present': False, 'valid_elf': False}
                    continue
                with archive.open(entry) as stream:
                    identity = elf_identity(stream.read(20))
                libs[lib] = {'present': True, 'valid_elf': identity == expected,
                             'elf_class': identity[0], 'elf_machine': identity[1],
                             'bytes': archive.getinfo(entry).file_size}
            results[abi] = {'libraries': libs, 'packaged': all(v['valid_elf'] for v in libs.values())}
    return results


def run(folder, aar, gradle):
    import onnx
    config = validate_metadata(folder)
    gradle_text = gradle.read_text(encoding='utf-8')
    match = re.search(r'com\.microsoft\.onnxruntime:onnxruntime-android:([\d.]+)', gradle_text)
    if not match or match[1] != '1.23.2':
        raise ValueError('Audit AAR version must match Android Gradle dependency')
    graphs = {}
    for name in GRAPHS:
        path = folder / name
        onnx.checker.check_model(str(path))
        model = onnx.load(str(path), load_external_data=False)
        graphs[name] = {'bytes': path.stat().st_size, 'sha256': digest(path),
                        'ir_version': model.ir_version,
                        'opsets': {o.domain or 'ai.onnx': o.version for o in model.opset_import},
                        'operators': dict(Counter((n.domain or 'ai.onnx') + ':' + n.op_type for n in model.graph.node)),
                        'inputs': [v.name for v in model.graph.input],
                        'outputs': [v.name for v in model.graph.output],
                        'external_initializers': sum(t.data_location == onnx.TensorProto.EXTERNAL for t in model.graph.initializer)}
    abis = audit_aar(aar)
    return {'status': 'static-audit-complete', 'onnxruntime_android_version': match[1],
            'aar_sha256': digest(aar), 'abis': abis, 'graphs': graphs,
            'model_dimensions': {k: config[k] for k in ('vocab_size', 'd_model', 'decoder_attention_heads', 'decoder_layers')},
            'static_checks_passed': all(v['packaged'] for v in abis.values()) and all(not g['external_initializers'] for g in graphs.values()),
            'android_validated': False, 'armv7_validated': False, 'arm64_validated': False,
            'limitations': ['ABI packaging and ONNX checker only; not Android kernel execution.',
                            'No proof of ARM operator support, device memory admission, tokenizer parity or latency.']}


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--folder', type=Path, required=True)
    p.add_argument('--aar', type=Path, required=True)
    p.add_argument('--gradle', type=Path, required=True)
    p.add_argument('--report', type=Path, required=True)
    args = p.parse_args()
    write_json(args.report, run(args.folder, args.aar, args.gradle))