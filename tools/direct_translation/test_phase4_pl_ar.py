"""Dependency-free tests of group scheduling, lifecycle and acceptance."""
from dataclasses import asdict
import unittest
from types import SimpleNamespace

from benchmark_pl_ar import SAMPLES, EXTRA_SAMPLES
from phase4_lifecycle import POLICIES, groups, translate_group
from phase4_pl_ar import summary, compare, select_stress
from prepare_pl_ar import GRAPHS


class FakeEngine:
    def __init__(self, policy):
        self.policy = policy
        self.events = []
        self.warm = None

    def load(self, graph):
        self.events.append(('load', graph))
        return graph

    def encode(self, session, text):
        self.events.append(('encode', text))
        return {'text': text, 'limit': 3, 'ended': False}

    def step(self, session, state, first):
        self.events.append(('step', session, state['text'], first))
        if not first:
            state['ended'] = True

    def finish(self, state):
        if not state['ended']:
            raise ValueError('incomplete')
        return state['text']

    def cleanup(self, stage):
        self.events.append(('cleanup', stage))


def fake_snapshot():
    return {'rss_mib': 100, 'hwm_mib': 110}


def fixture(name, peak=500, elapsed=400, rounds=2, output_suffix=''):
    policy = POLICIES[name]
    rows = [(r, t, a) for r in range(1, rounds + 1) for t, a in SAMPLES + EXTRA_SAMPLES]
    return {'policy': name, 'settings': asdict(policy), 'rounds': rounds, 'machine': 'x86_64',
            'platform': 'Linux', 'ort': '1.23.2', 'peak_rss_mib': peak,
            'baseline_rss_mib': 90, 'final_rss_mib': 100,
            'groups': [{'size': len(g), 'elapsed_ms': elapsed, 'load_ms': 100, 'inference_ms': 200,
                        'cleanup_ms': 0, 'loads': 2 if policy.merged else 3, 'released_rss_mib': 100,
                        'samples': [{'round': r, 'polish': t, 'output': a + output_suffix, 'eos': True,
                                     'ready_ms': elapsed - 1} for r, t, a in g]}
                       for g in groups(rows, policy.group)]}


class Phase4Tests(unittest.TestCase):
    def test_bounds(self):
        self.assertEqual(list(groups(list(range(7)), 3)), [[0, 1, 2], [3, 4, 5], [6]])
        with self.assertRaises(ValueError):
            list(groups([1], 7))

    def test_split_reuses_three_sessions(self):
        engine = FakeEngine(POLICIES['split-group3'])
        items = [(1, 'a'), (1, 'b'), (1, 'c')]
        row = translate_group(engine, items, snapshot=fake_snapshot)
        self.assertEqual(row['loads'], 3)
        self.assertEqual([e[1] for e in engine.events if e[0] == 'load'], list(GRAPHS))
        self.assertEqual([s['output'] for s in row['samples']], ['a', 'b', 'c'])
        self.assertLess(engine.events.index(('cleanup', 'encoder')), engine.events.index(('load', GRAPHS[1])))

    def test_merged_reuses_two_sessions(self):
        engine = FakeEngine(POLICIES['merged-group3'])
        row = translate_group(engine, [(1, 'a'), (1, 'b')], snapshot=fake_snapshot)
        self.assertEqual(row['loads'], 2)
        self.assertIsNone(engine.warm)

    def test_warm_decoder_reused(self):
        engine = FakeEngine(POLICIES['merged-warm3'])
        self.assertEqual(translate_group(engine, [(1, 'a')], snapshot=fake_snapshot)['loads'], 2)
        self.assertEqual(translate_group(engine, [(1, 'b')], snapshot=fake_snapshot)['loads'], 1)

    def test_no_prepack_isolated(self):
        p = POLICIES['no-prepack']
        self.assertFalse(p.prepacking)
        self.assertEqual(p.cleanup, POLICIES['baseline'].cleanup)
        self.assertEqual(p.group, 1)

    def test_group_limit(self):
        with self.assertRaises(ValueError):
            translate_group(FakeEngine(POLICIES['baseline']), [(1, 'a'), (1, 'b')], snapshot=fake_snapshot)

    def test_metrics_and_parity(self):
        base = fixture('baseline')
        candidate = fixture('split-group3', peak=350, elapsed=900)
        a, b = summary(base, 'baseline', 2), summary(candidate, 'split-group3', 2)
        self.assertEqual(b['ms_per_sentence'], 300)
        self.assertEqual(b['loads_per_sentence'], 1)
        self.assertTrue(compare(base, candidate, a, b)['eligible'])

    def test_reject_latency_even_if_throughput_improves(self):
        base = fixture('baseline')
        candidate = fixture('split-group6', peak=350, elapsed=1800)
        a, b = summary(base, 'baseline', 2), summary(candidate, 'split-group6', 2)
        decision = compare(base, candidate, a, b)
        self.assertTrue(decision['checks']['throughput'])
        self.assertFalse(decision['checks']['delivery'])
        self.assertFalse(decision['eligible'])

    def test_reject_output_difference(self):
        base = fixture('baseline')
        candidate = fixture('split-group3', peak=350, elapsed=900, output_suffix='!')
        decision = compare(base, candidate, summary(base, 'baseline', 2), summary(candidate, 'split-group3', 2))
        self.assertFalse(decision['checks']['exact_text_parity'])

    def test_reject_incomplete_and_bad_memory(self):
        r = fixture('baseline')
        r['groups'][0]['samples'][0]['eos'] = False
        with self.assertRaises(ValueError):
            summary(r, 'baseline', 2)
        r = fixture('baseline')
        r['final_rss_mib'] = 501
        with self.assertRaises(ValueError):
            summary(r, 'baseline', 2)

    def test_stress_low_memory_even_if_slow(self):
        base = fixture('baseline')
        a = summary(base, 'baseline', 2)
        screen = {'baseline': a}
        for name, peak, elapsed in [('no-prepack', 300, 600), ('split-group3', 400, 900)]:
            candidate = fixture(name, peak, elapsed)
            b = summary(candidate, name, 2)
            screen[name] = {**b, 'comparison': compare(base, candidate, a, b)}
        self.assertEqual(select_stress(screen), ['no-prepack', 'split-group3'])

    def test_retained_growth_gate(self):
        base = fixture('baseline', rounds=20)
        candidate = fixture('split-group3', peak=350, elapsed=900, rounds=20)
        for g in candidate['groups'][-4:]:
            g['released_rss_mib'] += 20
        decision = compare(base, candidate, summary(base, 'baseline', 20), summary(candidate, 'split-group3', 20), stress=True)
        self.assertFalse(decision['checks']['retained_growth'])


if __name__ == '__main__':
    unittest.main()