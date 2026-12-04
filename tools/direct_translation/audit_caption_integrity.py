"""Pinned-model text audit. Checks decoder intervention and input separation, not speech accuracy."""
import argparse
import json
from pathlib import Path
import sys

from benchmark_pl_ar import SAMPLES, EXTRA_SAMPLES
from phase4_lifecycle import Engine, POLICIES, translate_group
from publish_model import verify_folder


class AuditedEngine(Engine):
    def __init__(self, folder, intervention_limit):
        super().__init__(folder, POLICIES['split-group3'])
        self.intervention_limit = intervention_limit
        self.latest_logits = None
        self.rejections = 0
        self.interventions = 0
    def outputs(self, session, feed):
        result = super().outputs(session, feed)
        if 'logits' in result:
            self.latest_logits = result['logits'][0, -1]
        return result
    def step(self, session, state, first):
        super().step(session, state, first)
        scores = self.latest_logits
        allowed = scores.copy()
        allowed[[self.pad, self.start]] = -self.np.inf
        chosen = self.eos if state['ended'] else state['history'][-1]
        # Same strict-score comparison as MarianGreedySelection. No probability threshold.
        if float(allowed.max()) > float(scores[chosen]):
            self.interventions += 1
            state['interventions'] = state.get('interventions', 0) + 1
            if state['interventions'] >= self.intervention_limit:
                state['rejected'] = True
                state['ended'] = True
    def finish(self, state):
        if state.get('rejected'):
            self.rejections += 1
            return ''
        return super().finish(state)


def execute(folder, texts, limit):
    engine = AuditedEngine(folder, limit)
    results = []
    try:
        for start in range(0, len(texts), 3):
            row = translate_group(engine, list(enumerate(texts[start:start + 3], start)))
            for sample in row['samples']:
                # The lifecycle helper assumes successful output. Override its flag for rejection.
                sample['eos'] = bool(sample['output'])
                sample['status'] = 'completed' if sample['output'] else 'rejected_intervention'
            results.extend(row['samples'])
        return {'intervention_limit':limit, 'interventions':engine.interventions,
                'rejected':engine.rejections, 'samples':results}
    finally:
        engine.close()


def run(folder, report):
    verify_folder(folder)
    controls = [text for text, _ in SAMPLES + EXTRA_SAMPLES]
    before = execute(folder, controls, 3)
    after = execute(folder, controls, 1)
    same = [row['output'] for row in before['samples']] == [row['output'] for row in after['samples']]
    # These are recognizer-like endpoint-separated text probes, not recordings or gold data.
    probes = ['Nie wiem\nProszę poczekać', 'To nie jest prawda\nMasz rację',
              'Czy kupiłeś bilet\nNie jeszcze nie', 'Mam kota\nOn ma psa']
    joined = execute(folder, [' '.join(p.split()) for p in probes], 1)
    independent = execute(folder, [line for p in probes for line in p.splitlines()], 1)
    boundary_rows = []
    offset = 0
    for index, probe in enumerate(probes):
        lines = probe.splitlines()
        rows = independent['samples'][offset:offset + len(lines)]
        boundary_rows.append({'source':probe, 'joined_source_output':joined['samples'][index]['output'],
                              'separate_inputs':[r['polish'] for r in rows],
                              'separate_outputs':[r['output'] for r in rows]})
        offset += len(lines)
    rain = after['samples'][1]['output']
    value = {'schema':1, 'kind':'caption-integrity-text-audit',
             'revision':'0284a0a28fef5f4a87984e1887a6fd64cdb58604',
             'controls_unchanged':same, 'before':before, 'after':after,
             'boundary_probes':boundary_rows,
             'known_temporal_mismatch_observed': 'الليلة' in rain,
             'manual_review_note':'Dzisiaj means today. A result saying tonight is a meaning error in the installed translation path even with clean input.',
             'limits':['Linux CPU text inference only; no TV latency or live audio tested.',
                       'Exact output parity is not a semantic accuracy score.',
                       'Newline probes verify separate translation inputs, not a measured reduction in hallucination rate.',
                       'Rejecting intervention can omit legitimate repeated speech; no word-confidence filter was added.']}
    report.write_text(json.dumps(value,ensure_ascii=False,indent=2)+'\n')
    print(json.dumps({k:value[k] for k in ('controls_unchanged','known_temporal_mismatch_observed')},ensure_ascii=False))
    print(json.dumps({'before_interventions':before['interventions'],'after_interventions':after['interventions'],
                      'after_rejections':after['rejected'],'boundary_probes':boundary_rows},ensure_ascii=False))
    if not same:
        print('Control outputs changed: inspect report before accepting a quality claim.',file=sys.stderr)


if __name__ == '__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--model',type=Path,required=True)
    parser.add_argument('--report',type=Path,required=True)
    args=parser.parse_args()
    run(args.model,args.report)