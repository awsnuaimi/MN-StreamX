"""Three persistent ORT sessions, one mmap and shared zero-copy initializers.

Stage-specific read-only pages may be evicted without destroying sessions.
This is a host reference implementation, not automatic activation on a TV.
"""
from __future__ import annotations
import gc
import mmap
from pathlib import Path
import threading

from shared_store import validate, GRAPH_NAMES


class ResidentRuntime:
    def __init__(self, folder: Path, *, paged: bool = True):
        import numpy as np
        import onnxruntime as ort
        self.manifest = validate(folder)
        self.paged = paged
        self.lock = threading.RLock()
        self.stream = (folder / 'shared.bin').open('rb')
        self.mapping = mmap.mmap(self.stream.fileno(), 0, access=mmap.ACCESS_READ)
        self.arrays, self.values, self.sessions = [], [], {}
        self.closed = False
        self.stage = None
        self.pointer_checks = []
        try:
            for row in self.manifest['weights']:
                dtype = {1: np.dtype('<f4'), 2: np.dtype('u1')}[row['dtype']]
                array = np.ndarray(tuple(row['shape']), dtype=dtype, buffer=self.mapping,
                                   offset=row['offset'])
                value = ort.OrtValue.ortvalue_from_numpy(array)
                # Refuse a silent copy: memory ownership is the point of this design.
                same = value.data_ptr() == array.ctypes.data
                self.pointer_checks.append(same)
                if not same:
                    raise RuntimeError('ORT copied a shared initializer')
                self.arrays.append(array)
                self.values.append(value)
            for graph in self.manifest['graphs']:
                options = ort.SessionOptions()
                options.intra_op_num_threads = 1
                options.inter_op_num_threads = 1
                options.enable_cpu_mem_arena = False
                options.enable_mem_pattern = False
                options.graph_optimization_level = ort.GraphOptimizationLevel.ORT_DISABLE_ALL
                options.add_session_config_entry('session.disable_prepacking', '1')
                options.add_session_config_entry('session.intra_op.allow_spinning', '0')
                options.add_session_config_entry('session.inter_op.allow_spinning', '0')
                for binding in graph['bindings']:
                    options.add_initializer(binding['name'], self.values[binding['weight_id']])
                self.sessions[graph['name']] = ort.InferenceSession(
                    str(folder / graph['name']), options, providers=['CPUExecutionProvider'])
            if self.paged:
                self.evict(None)
        except BaseException:
            self.close()
            raise

    def evict(self, active_graph: str | None) -> None:
        if not self.paged:
            return
        if not hasattr(self.mapping, 'madvise'):
            raise RuntimeError('Page eviction is unavailable on this host')
        page = mmap.PAGESIZE
        for row in self.manifest['weights']:
            if active_graph is not None and active_graph in row['graphs']:
                continue
            # Evict only complete pages inside this immutable tensor's range.
            start = ((row['offset'] + page - 1) // page) * page
            end = ((row['offset'] + row['bytes']) // page) * page
            if end > start:
                self.mapping.madvise(mmap.MADV_DONTNEED, start, end - start)
        self.stage = active_graph

    def outputs(self, graph: str, feed: dict) -> dict:
        with self.lock:
            if self.closed or graph not in self.sessions:
                raise RuntimeError('Resident runtime is closed or graph is unknown')
            if self.stage != graph:
                self.evict(graph)
            session = self.sessions[graph]
            names = {item.name for item in session.get_inputs()}
            if names != feed.keys():
                raise ValueError('Graph input mismatch')
            return dict(zip((item.name for item in session.get_outputs()), session.run(None, feed)))

    def park(self):
        with self.lock:
            self.evict(None)

    def close(self):
        with self.lock:
            if self.closed:
                return
            self.closed = True
            self.sessions.clear()
            self.values.clear()
            self.arrays.clear()
            gc.collect()
            # Callers must release output arrays before closing; store remains valid
            # if Python refuses to unmap an exported view during error cleanup.
            try:
                self.mapping.close()
            except BufferError:
                pass
            self.stream.close()