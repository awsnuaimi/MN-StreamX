"""Text-arrival simulation driven by measured ONNX group execution times.
Virtual arrival times and synthetic handoff are NOT measured Vosk timings.
"""
import argparse
import math
from pathlib import Path
import platform
import statistics

from benchmark_pl_ar import SAMPLES, EXTRA_SAMPLES, parse_proc_status
from phase4_lifecycle import Engine, POLICIES, groups, translate_group
from prepare_pl_ar import write_json

POLICY_NAMES = ('baseline', 'no-prepack-group-gc', 'split-group3', 'split-group6')
SCENARIOS = {
    'dialogue': ((1500, 1000, 1800, 750), 0),
    'burst': ((180, 220, 180, 180, 220, 2500), 0),
    'handoff-model': ((400, 400, 500, 1400), 900),
    'overload': ((25,), 900),
}
QUEUE_LIMIT = 12
TARGET_PEAK_MIB = 300


def percentile(values, fraction=.95):
    return sorted(values)[math.ceil(len(values) * fraction) - 1] if values else None


def arrivals(count, intervals):
    if count < 1 or not intervals or any(x <= 0 for x in intervals):
        raise ValueError('Invalid arrival schedule')
    stamp = 0
    rows = []
    for i in range(count):
        rows.append((i, (SAMPLES + EXTRA_SAMPLES)[i % 12][0], stamp))
        stamp += intervals[i % len(intervals)]
    return rows


def simulate(items, group_limit, execute, handoff_ms=0, queue_limit=QUEUE_LIMIT):
    """Single server, FIFO, no wait to fill groups; drop oldest pending on overload.
    execute receives (sequence ID, text) and measures a real (or test fake) group.
    New arrivals during service are queued when the server next becomes idle.
    """
    if not 1 <= group_limit <= 6 or queue_limit < group_limit or handoff_ms < 0:
        raise ValueError('Invalid queue policy')
    if not items or any(a[2] > b[2] for a, b in zip(items, items[1:])):
        raise ValueError('Invalid arrivals')
    if len({x[0] for x in items}) != len(items):
        raise ValueError('Duplicate sequence ID')
    now = float(items[0][2])
    index = 0
    pending, dropped, completed, batches = [], [], [], []
    max_pending = 0
    busy_ms = 0.
    while index < len(items) or pending:
        if not pending and index < len(items):
            now = max(now, items[index][2])
        while index < len(items) and items[index][2] <= now:
            if len(pending) == queue_limit:
                dropped.append(pending.pop(0)[0])
            pending.append(items[index])
            index += 1
            max_pending = max(max_pending, len(pending))
        chosen, pending = pending[:group_limit], pending[group_limit:]
        if not chosen:
            continue
        start = now
        row = execute([(i, text) for i, text, _ in chosen])
        elapsed = row['elapsed_ms']
        if not math.isfinite(elapsed) or elapsed <= 0:
            raise ValueError('Invalid execution duration')
        if [(s['round'], s['polish']) for s in row['samples']] != [(i, text) for i, text, _ in chosen]:
            raise ValueError('Output order mismatch')
        for (i, text, arrived), sample in zip(chosen, row['samples']):
            ready = sample['ready_ms']
            if not math.isfinite(ready) or not 0 <= ready <= elapsed + .01 or not sample['eos'] or not sample['output'].strip():
                raise ValueError('Invalid completion')
            completed.append({'id': i, 'polish': text, 'output': sample['output'],
                              'arrival_ms': arrived, 'queue_wait_ms': start - arrived,
                              'delivery_ms': start + handoff_ms + ready - arrived})
        busy_ms += elapsed + handoff_ms
        now += elapsed + handoff_ms
        batches.append(row)
    if sorted([s['id'] for s in completed] + dropped) != sorted(x[0] for x in items):
        raise ValueError('Unaccounted sentence')
    return {'arrived': len(items), 'completed': len(completed), 'dropped': len(dropped),
            'dropped_ids': dropped, 'max_pending': max_pending,
            'coverage': len(completed) / len(items), 'groups': len(batches),
            'max_group': max(g['size'] for g in batches),
            'mean_group': len(completed) / len(batches),
            'p95_delivery_ms': percentile([s['delivery_ms'] for s in completed]),
            'max_delivery_ms': max(s['delivery_ms'] for s in completed),
            'p95_queue_ms': percentile([s['queue_wait_ms'] for s in completed]),
            'model_ms_per_sentence': sum(g['elapsed_ms'] for g in batches) / len(completed),
            'loads_per_sentence': sum(g['loads'] for g in batches) / len(completed),
            'busy_ms': busy_ms, 'virtual_finish_ms': now,
            'synthetic_handoff_ms_per_group': handoff_ms,
            'samples': completed, 'batch_metrics': batches}


def peak_metrics(snapshots):
    if not snapshots or any(not math.isfinite(s[k]) or s[k] <= 0 for s in snapshots for k in ('rss_mib','hwm_mib')):
        raise ValueError('Invalid RSS/HWM readings')
    # /proc counters can differ slightly between samples. Preserve both; use
    # the largest observed RSS or HWM, not a tolerance that hides memory use.
    rss = max(s['rss_mib'] for s in snapshots)
    hwm = max(s['hwm_mib'] for s in snapshots)
    return {'peak_rss_mib': max(rss, hwm), 'max_sampled_rss_mib': rss,
            'max_reported_hwm_mib': hwm, 'rss_exceeds_hwm_mib': max(0., rss-hwm)}


def run(folder, name, scenario):
    policy = POLICIES[name]
    snapshots = []
    def sample():
        raw = parse_proc_status(Path("/proc/self/status").read_text(encoding="utf-8"))
        value = {"rss_mib": raw["VmRSS"], "hwm_mib": raw["VmHWM"]}
        snapshots.append(value)
        return value
    sample()
    engine = Engine(folder, policy)
    baseline = sample()
    def execute(items):
        return translate_group(engine, items, snapshot=sample)
    try:
        if scenario == 'stress':
            items = [(i, (SAMPLES + EXTRA_SAMPLES)[i % 12][0]) for i in range(240)]
            batches = [execute(g) for g in groups(items, policy.group)]
            rows = [s for g in batches for s in g['samples']]
            if [(s['round'], s['polish']) for s in rows] != items or not all(s['eos'] and s['output'].strip() for s in rows):
                raise ValueError('Incomplete stress test')
            released = [g['released_rss_mib'] for g in batches]
            block = max(1, 24 // policy.group)
            result = {'completed': len(rows), 'samples': rows,
                      'model_ms_per_sentence': sum(g['elapsed_ms'] for g in batches) / len(rows),
                      'p95_ready_ms': percentile([s['ready_ms'] for s in rows]),
                      'retained_growth_mib': statistics.median(released[-block:]) - statistics.median(released[:block]),
                      'loads_per_sentence': sum(g['loads'] for g in batches)/len(rows)}
        else:
            intervals, handoff = SCENARIOS[scenario]
            result = simulate(arrivals(72, intervals), policy.group, execute, handoff)
    finally:
        engine.close()
        final = sample()
    return {**result, **peak_metrics(snapshots), 'baseline_rss_mib': baseline['rss_mib'],
            'final_rss_mib': final['rss_mib'], 'policy': name, 'scenario': scenario,
            'machine': platform.machine(), 'platform': platform.platform(), 'ort': engine.ort.__version__}


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('folder', type=Path)
    p.add_argument('report', type=Path)
    p.add_argument('--policy', choices=POLICY_NAMES, required=True)
    p.add_argument('--scenario', choices=(*SCENARIOS, 'stress'), required=True)
    args = p.parse_args()
    write_json(args.report, run(args.folder, args.policy, args.scenario))