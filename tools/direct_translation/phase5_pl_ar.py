"""Run independent workers, assess speed/memory tradeoffs and report limitations."""
import argparse
import json
from pathlib import Path
import subprocess
import sys

from phase5_realtime import POLICY_NAMES, SCENARIOS, TARGET_PEAK_MIB
from prepare_pl_ar import write_json


def same_host(a, b):
    return all(a[k] == b[k] for k in ('machine', 'platform', 'ort'))


def text_parity(reference, candidate, scenario):
    # Compare every completed sentence against the reference stress output,
    # including sequences the baseline might drop in an overload simulation.
    expected = {s['round']: (s['polish'], s['output']) for s in reference['samples']}
    key = 'round' if scenario == 'stress' else 'id'
    return all(expected.get(s[key]) == (s['polish'], s['output']) for s in candidate['samples'])


def stress_decision(base, candidate):
    a, b = base['peak_rss_mib'], candidate['peak_rss_mib']
    speed = candidate['model_ms_per_sentence'] / base['model_ms_per_sentence']
    saved = a - b
    # Accept a meaningful speed OR memory gain, not necessarily both.
    # Never permit a candidate above the absolute host ceiling, or one
    # materially worse in the other dimension.
    checks = {'same_host': same_host(base, candidate),
              'complete': candidate['completed'] == base['completed'] == 240,
              'exact_text_parity': text_parity(base, candidate, 'stress'),
              'under_host_ceiling': b < TARGET_PEAK_MIB,
              'memory_regression_at_most_5_mib': b <= a + 5,
              'speed_regression_at_most_5_percent': speed <= 1.05,
              'meaningful_improvement': saved >= 10 or speed <= .85,
              'retained_growth_at_most_15_mib': candidate['retained_growth_mib'] <= 15}
    return {'checks': checks, 'eligible': all(checks.values()), 'peak_saved_mib': saved,
            'speed_ratio': speed}


def realtime_decision(reference, base, candidate, scenario):
    checks = {'same_host': same_host(base, candidate) and same_host(reference, candidate),
              'exact_text_parity': text_parity(reference, candidate, scenario),
              'under_host_ceiling': candidate['peak_rss_mib'] < TARGET_PEAK_MIB,
              'no_coverage_regression': candidate['coverage'] >= base['coverage'],
              'no_excess_delivery_delay': candidate['p95_delivery_ms'] <= max(base['p95_delivery_ms'] * 1.15, base['p95_delivery_ms'] + 100)}
    if scenario == 'dialogue':
        checks['no_drops'] = candidate['dropped'] == 0
    return {'checks': checks, 'eligible': all(checks.values())}


def worker(root, policy, scenario):
    dest = root / f'phase5-{scenario}-{policy}.json'
    subprocess.run([sys.executable, str(Path(__file__).with_name('phase5_realtime.py')),
                    str(root / 'candidate'), str(dest), '--policy', policy, '--scenario', scenario],
                   check=True, timeout=1200)
    return json.loads(dest.read_text(encoding='utf-8'))


def compact(report):
    return {k: v for k, v in report.items() if k not in ('samples', 'batch_metrics', 'dropped_ids')}


def run(root):
    dest = root / 'phase5-report.json'
    report = {'status': 'started', 'stress': {}, 'scenarios': {}, 'recommended_host_policy': None,
              'android_validated': False, 'armv7_validated': False, 'arm64_validated': False,
              'host_ceiling_mib': TARGET_PEAK_MIB,
              'limitations': ['Linux text-only test, actual ONNX group times but virtual arrival schedule.',
                              '900 ms handoff is a synthetic cost, not measured Vosk or Android performance.',
                              'Queue drops oldest pending text when full; every drop counted.',
                              '12 repeated samples, exact text parity not semantic quality.',
                              'No device playback, audio capture, UI timing or ARM execution.',
                              'No malloc_trim in tested profiles; Python GC still differs from Android.']}
    try:
        reference = worker(root, 'baseline', 'stress')
        report['stress']['baseline'] = compact(reference)
        write_json(dest, report)
        for name in POLICY_NAMES[1:]:
            try:
                row = worker(root, name, 'stress')
                report['stress'][name] = {**compact(row), 'comparison': stress_decision(reference, row)}
            except Exception as exc:
                report['stress'][name] = {'error': f'{type(exc).__name__}: {exc}'}
            write_json(dest, report)
        for scenario in SCENARIOS:
            base = worker(root, 'baseline', scenario)
            report['scenarios'][scenario] = {'baseline': compact(base)}
            for name in POLICY_NAMES[1:]:
                try:
                    row = worker(root, name, scenario)
                    report['scenarios'][scenario][name] = {**compact(row), 'comparison': realtime_decision(reference, base, row, scenario)}
                except Exception as exc:
                    report['scenarios'][scenario][name] = {'error': f'{type(exc).__name__}: {exc}'}
                write_json(dest, report)
        eligible = [name for name in POLICY_NAMES[1:] if report['stress'][name].get('comparison', {}).get('eligible')
                    and all(report['scenarios'][scenario][name].get('comparison', {}).get('eligible')
                            for scenario in ('dialogue', 'burst', 'handoff-model'))]
        # Overload is diagnostic, not a requirement for impossible throughput.
        if eligible:
            report['recommended_host_policy'] = min(eligible, key=lambda n: (
                -report['scenarios']['handoff-model'][n]['coverage'],
                report['scenarios']['handoff-model'][n]['p95_delivery_ms'],
                report['stress'][n]['peak_rss_mib']))
        report['status'] = 'host-policy-accepted' if eligible else 'no-host-improvement-accepted'
    except Exception as exc:
        report['status'] = 'phase5-error'
        report['error'] = f'{type(exc).__name__}: {exc}'
        raise
    finally:
        write_json(dest, report)
        print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--output', type=Path, required=True)
    run(p.parse_args().output)