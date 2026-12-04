"""Lossless shared weight storage for the pinned PL-AR graphs.

This changes representation and ownership, never graph nodes or trained values.
The original model directory remains immutable. Derivatives live elsewhere.
"""
from __future__ import annotations
import hashlib
import json
import math
from pathlib import Path
import shutil
import tempfile

ALIGNMENT = 16384
MIN_EXTERNAL = 65536
GRAPH_NAMES = ('encoder_model.onnx', 'decoder_model.onnx', 'decoder_with_past_model.onnx')


def digest(path: Path) -> str:
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def build(source: Path, destination: Path, *, verify_pinned: bool = True) -> dict:
    import onnx
    if verify_pinned:
        import sys
        sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
        from publish_model import verify_folder
        verify_folder(source)
    if destination.exists():
        raise ValueError('Derivative destination already exists')
    destination.parent.mkdir(parents=True, exist_ok=True)
    staging = Path(tempfile.mkdtemp(prefix=destination.name + '.incoming-', dir=destination.parent))
    records, graphs, offsets = [], [], {}
    try:
        with (staging / 'shared.bin').open('wb') as data:
            for name in GRAPH_NAMES:
                model = onnx.load(source / name, load_external_data=False)
                bindings = []
                for tensor in model.graph.initializer:
                    if len(tensor.raw_data) < MIN_EXTERNAL:
                        continue
                    raw = tensor.raw_data
                    sha = hashlib.sha256(raw).hexdigest()
                    key = (tensor.data_type, tuple(tensor.dims), sha)
                    entry = offsets.get(key)
                    if entry is None:
                        data.write(bytes((-data.tell()) % ALIGNMENT))
                        entry = {'id': len(records), 'dtype': tensor.data_type,
                                 'shape': list(tensor.dims), 'offset': data.tell(),
                                 'bytes': len(raw), 'sha256': sha, 'graphs': []}
                        data.write(raw)
                        records.append(entry)
                        offsets[key] = entry
                    if name not in entry['graphs']:
                        entry['graphs'].append(name)
                    bindings.append({'name': tensor.name, 'weight_id': entry['id']})
                    tensor.ClearField('raw_data')
                    tensor.ClearField('external_data')
                    tensor.data_location = onnx.TensorProto.EXTERNAL
                    for key_name, value in (('location', 'shared.bin'),
                                            ('offset', str(entry['offset'])),
                                            ('length', str(entry['bytes']))):
                        field = tensor.external_data.add()
                        field.key, field.value = key_name, value
                target = staging / name
                # Serialization preserves all operators and small constants exactly.
                target.write_bytes(model.SerializeToString())
                graphs.append({'name': name, 'source_sha256': digest(source / name),
                               'sha256': digest(target), 'bytes': target.stat().st_size,
                               'bindings': bindings})
            data.write(bytes((-data.tell()) % ALIGNMENT))
        manifest = {'schema': 1, 'kind': 'mnx-root-shared-weights', 'alignment': ALIGNMENT,
                    'minimum_external_bytes': MIN_EXTERNAL, 'graphs': graphs, 'weights': records,
                    'weights_bytes': (staging / 'shared.bin').stat().st_size,
                    'weights_sha256': digest(staging / 'shared.bin'),
                    'numeric_transform': 'none', 'android_validated': False}
        (staging / 'resident-manifest.json').write_text(
            json.dumps(manifest, ensure_ascii=False, indent=2) + '\n')
        for name in GRAPH_NAMES:
            onnx.checker.check_model(str(staging / name))
        validate(staging)
        staging.rename(destination)
        return manifest
    finally:
        if staging.exists():
            shutil.rmtree(staging)


def validate(folder: Path) -> dict:
    manifest = json.loads((folder / 'resident-manifest.json').read_text())
    if (manifest.get('schema'), manifest.get('kind'), manifest.get('numeric_transform')) != (
            1, 'mnx-root-shared-weights', 'none'):
        raise ValueError('Unknown resident format')
    if [g['name'] for g in manifest['graphs']] != list(GRAPH_NAMES):
        raise ValueError('Unexpected graph set')
    data = folder / 'shared.bin'
    if data.stat().st_size != manifest['weights_bytes'] or digest(data) != manifest['weights_sha256']:
        raise ValueError('Weight store integrity mismatch')
    last_end = 0
    with data.open('rb') as stream:
        for index, row in enumerate(manifest['weights']):
            if (row['id'] != index or row['offset'] % ALIGNMENT or row['offset'] < last_end
                    or row['bytes'] < MIN_EXTERNAL or row['offset'] + row['bytes'] > data.stat().st_size
                    or not row['graphs'] or not set(row['graphs']).issubset(GRAPH_NAMES)
                    or row['dtype'] not in (1, 2) or not 1 <= len(row['shape']) <= 8
                    or any(type(dim) is not int or not 1 <= dim <= 1000000 for dim in row['shape'])
                    or math.prod(row['shape']) * {1: 4, 2: 1}.get(row['dtype'], 0) != row['bytes']):
                raise ValueError('Invalid shared tensor range')
            stream.seek(row['offset'])
            hasher = hashlib.sha256()
            remaining = row['bytes']
            while remaining:
                block = stream.read(min(65536, remaining))
                if not block:
                    raise ValueError('Truncated shared tensor')
                hasher.update(block)
                remaining -= len(block)
            if hasher.hexdigest() != row['sha256']:
                raise ValueError('Shared tensor checksum mismatch')
            last_end = row['offset'] + row['bytes']
    for graph in manifest['graphs']:
        path = folder / graph['name']
        if path.stat().st_size != graph['bytes'] or digest(path) != graph['sha256']:
            raise ValueError('Graph integrity mismatch')
        names = [entry['name'] for entry in graph['bindings']]
        if len(set(names)) != len(names):
            raise ValueError('Duplicate graph binding')
        if any(not 0 <= entry['weight_id'] < len(manifest['weights']) for entry in graph['bindings']):
            raise ValueError('Invalid shared weight binding')
    return manifest