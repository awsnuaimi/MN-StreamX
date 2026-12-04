"""Real ORT toy graphs: sharing, parity, paging, lifetime and corrupt-store rejection."""
import json
from pathlib import Path
import sys
import tempfile
import unittest
import numpy as np
import onnx
from onnx import helper, numpy_helper, TensorProto

sys.path.insert(0, str(Path(__file__).resolve().parent))
from shared_store import build, validate, GRAPH_NAMES
from resident_runtime import ResidentRuntime


class RootEngineTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary.name)
        self.source = self.root / 'original'
        self.source.mkdir()
        self.derived = self.root / 'shared'
        weight = np.arange(128 * 128, dtype=np.float32).reshape(128, 128) / 16384
        for name in GRAPH_NAMES:
            graph = helper.make_graph([helper.make_node('MatMul', ['X', 'W'], ['Y'])], name,
                [helper.make_tensor_value_info('X', TensorProto.FLOAT, [1, 128])],
                [helper.make_tensor_value_info('Y', TensorProto.FLOAT, [1, 128])],
                [numpy_helper.from_array(weight, 'W')])
            model = helper.make_model(graph, opset_imports=[helper.make_opsetid('', 13)], ir_version=8)
            onnx.save(model, self.source / name)
        self.before = {p.name: p.read_bytes() for p in self.source.iterdir()}
        self.manifest = build(self.source, self.derived, verify_pinned=False)
    def tearDown(self):
        self.temporary.cleanup()
    def test_deduplicates_without_editing_originals(self):
        self.assertEqual(len(self.manifest['weights']), 1)
        self.assertEqual(self.manifest['weights'][0]['graphs'], list(GRAPH_NAMES))
        self.assertEqual({p.name:p.read_bytes() for p in self.source.iterdir()}, self.before)
    def test_real_graph_outputs_and_zero_copy(self):
        import onnxruntime as ort
        feed = {'X': np.ones((1, 128), dtype=np.float32)}
        with_runtime = ResidentRuntime(self.derived)
        try:
            self.assertTrue(all(with_runtime.pointer_checks))
            for _ in range(2):
                for name in GRAPH_NAMES:
                    expected = ort.InferenceSession(str(self.source / name)).run(None, feed)[0]
                    np.testing.assert_array_equal(expected, with_runtime.outputs(name, feed)['Y'])
                with_runtime.park()
        finally:
            with_runtime.close()
        with_runtime.close()
        with self.assertRaises(RuntimeError): with_runtime.outputs(GRAPH_NAMES[0], feed)
    def test_corrupt_store_rejected(self):
        with (self.derived / 'shared.bin').open('r+b') as data:
            data.write(b'\xff')
        with self.assertRaises(ValueError): validate(self.derived)
    def test_wrong_shape_rejected_even_when_graph_hashes_match(self):
        path = self.derived / 'resident-manifest.json'
        m = json.loads(path.read_text()); m['weights'][0]['shape'] = [1, 128]
        path.write_text(json.dumps(m))
        with self.assertRaises(ValueError): validate(self.derived)
    def test_wrong_binding_rejected(self):
        path = self.derived / 'resident-manifest.json'
        m = json.loads(path.read_text()); m['graphs'][0]['bindings'][0]['weight_id'] = 999
        path.write_text(json.dumps(m))
        with self.assertRaises(ValueError): validate(self.derived)
    def test_existing_destination_is_never_overwritten(self):
        with self.assertRaises(ValueError): build(self.source, self.derived, verify_pinned=False)


if __name__ == '__main__': unittest.main()