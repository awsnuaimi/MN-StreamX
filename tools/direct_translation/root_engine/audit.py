"""Independent-process parity, ownership and residency audit of the root prototype."""
from __future__ import annotations
import argparse
from dataclasses import replace
import gc
import json
import random
import statistics
from pathlib import Path
import subprocess
import sys
import threading
import time

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
from phase4_lifecycle import Engine, POLICIES, translate_group
from phase3_profiles import session_options
from benchmark_pl_ar import SAMPLES, EXTRA_SAMPLES
from shared_store import build, validate
from resident_runtime import ResidentRuntime


def memory():
    fields = {}
    for line in Path('/proc/self/status').read_text().splitlines():
        key, _, value = line.partition(':')
        if key in ('VmRSS', 'VmHWM'):
            fields[key] = int(value.split()[0])
    return fields


class SessionView:
    def __init__(self, runtime, graph):
        self.runtime, self.graph = runtime, graph
    def get_inputs(self):
        return self.runtime.sessions[self.graph].get_inputs()
    def get_outputs(self):
        return self.runtime.sessions[self.graph].get_outputs()
    def run(self, names, feed):
        result = self.runtime.outputs(self.graph, feed)
        return [result[i.name] for i in self.get_outputs()]


class ResidentEngine(Engine):
    def __init__(self, source, derived, paged):
        super().__init__(source, POLICIES['split-group3'])
        self.runtime = ResidentRuntime(derived, paged=paged)
    def load(self, graph):
        return SessionView(self.runtime, graph)
    def cleanup(self, stage):
        if stage == 'group':
            self.runtime.park()
            gc.collect()
    def close(self):
        self.runtime.close()


def worker(source, derived, mode):
    import onnxruntime as ort
    baseline = memory()
    samples = []
    stopped = threading.Event()
    def monitor():
        while not stopped.wait(.01):
            samples.append(memory())
    monitor_thread = threading.Thread(target=monitor)
    monitor_thread.start()
    began = time.perf_counter()
    engine = None
    try:
        if mode == 'baseline':
            engine = Engine(source, POLICIES['split-group3'])
            engine.options = session_options(ort, replace(engine.profile, threads=1, graph='disabled'))
        else:
            engine = ResidentEngine(source, derived, mode == 'paged')
        initialized = memory()
        init_ms = (time.perf_counter() - began) * 1000
        results = []
        # Text controls only; no Vosk, audio clock or playback in this audit.
        cases = [(i, text) for i, (text, _) in enumerate(SAMPLES + EXTRA_SAMPLES)]
        for group_start in range(0, len(cases), 3):
            row = translate_group(engine, cases[group_start:group_start + 3])
            results.append(row)
        pointer_checks = None if mode == 'baseline' else engine.runtime.pointer_checks
        final_idle = memory()
    finally:
        if engine is not None:
            engine.close()
        stopped.set()
        monitor_thread.join()
    final = memory()
    return {'mode': mode, 'ort': ort.__version__, 'initializer_zero_copy': pointer_checks,
            'baseline_kib': baseline, 'initialized_kib': initialized,
            'initialization_ms': init_ms, 'final_idle_kib': final_idle, 'closed_kib': final,
            'peak_sampled_rss_kib': max([baseline, final, *samples], key=lambda x:x['VmRSS'])['VmRSS'],
            'process_hwm_kib': final['VmHWM'], 'groups': results,
            'translation_ms': sum(r['elapsed_ms'] for r in results)}


def run(source, derived, report, trials=3):
    if not derived.exists():
        manifest = build(source, derived)
    else:
        manifest = validate(derived)
    if not 1 <= trials <= 10:
        raise ValueError('trials must be 1..10')
    rows = []
    order = [mode for _ in range(trials) for mode in ('baseline', 'resident', 'paged')]
    random.Random(917).shuffle(order)
    for mode in order:
        command = [sys.executable, str(Path(__file__).resolve()), '--worker', mode,
                   '--source', str(source), '--derived', str(derived)]
        result = subprocess.run(command, capture_output=True, text=True, check=True)
        row = json.loads(result.stdout)
        rows.append(row)
        print(json.dumps({k:row[k] for k in ('mode','initialization_ms','translation_ms',
              'peak_sampled_rss_kib','process_hwm_kib','final_idle_kib')},ensure_ascii=False),flush=True)
    def output(row):
        return [(s['polish'],s['output']) for group in row['groups'] for s in group['samples']]
    same = all(output(row) == output(rows[0]) for row in rows[1:])
    if not same:
        raise RuntimeError('Resident inference changed output tokens/text')
    if not all(all(row['initializer_zero_copy']) for row in rows if row['mode'] != 'baseline'):
        raise RuntimeError('Initializer buffer copying detected')
    summary = {}
    for mode in ('baseline', 'resident', 'paged'):
        runs = [r for r in rows if r['mode'] == mode]
        summary[mode] = {
            'trials':len(runs),
            'median_initialization_ms':statistics.median(r['initialization_ms'] for r in runs),
            'median_translation_ms':statistics.median(r['translation_ms'] for r in runs),
            'median_total_ms':statistics.median(r['initialization_ms'] + r['translation_ms'] for r in runs),
            'median_peak_sampled_rss_kib':statistics.median(r['peak_sampled_rss_kib'] for r in runs),
            'total_ms_range':[min(r['initialization_ms'] + r['translation_ms'] for r in runs),
                              max(r['initialization_ms'] + r['translation_ms'] for r in runs)]}
    value = {'schema':1, 'kind':'mnx-root-residency-audit','status':'host-parity-passed',
             'numeric_transform':'none','all_outputs_identical':same,
             'unique_weight_bytes':manifest['weights_bytes'],
             'graph_bytes':sum(g['bytes'] for g in manifest['graphs']), 'summary':summary, 'runs':rows,
             'limits':['Linux CPU only; not ARMv7 or Android.',
                       'Interleaved fresh processes, fixed seed 917; small host-only sample, no device speed guarantee.',
                       'Vosk, playback and production speech accuracy excluded.']}
    report.write_text(json.dumps(value,ensure_ascii=False,indent=2)+'\n')


if __name__ == '__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source',type=Path,required=True)
    parser.add_argument('--derived',type=Path,required=True)
    parser.add_argument('--report',type=Path)
    parser.add_argument('--trials',type=int,default=3)
    parser.add_argument('--worker',choices=('baseline','resident','paged'))
    args=parser.parse_args()
    if args.worker:
        print(json.dumps(worker(args.source,args.derived,args.worker),ensure_ascii=False))
    else:
        if args.report is None:
            parser.error('--report is required')
        run(args.source,args.derived,args.report,args.trials)