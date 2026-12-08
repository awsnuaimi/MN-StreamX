"""Prepare verified model inputs and run the compiled Kotlin/JNI buffer audit.

No downloads, model edits, Android performance claims or automatic activation.
Requires SentencePiece 0.2.0 and Java classes compiled as described in the guide.
"""
from __future__ import annotations
import argparse
import json
from pathlib import Path
import platform
import statistics
import subprocess
import sys
import tempfile

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
from benchmark_pl_ar import SAMPLES, EXTRA_SAMPLES
from publish_model import verify_folder


def run(model: Path, classpath: str, report: Path, rounds: int) -> None:
    import sentencepiece as spm
    verify_folder(model)
    if not 1 <= rounds <= 5:
        raise ValueError('rounds must be 1..5')
    cfg = json.loads((model / 'config.json').read_text())
    vocab = json.loads((model / 'vocab.json').read_text())
    reverse = {value: key for key, value in vocab.items()}
    source = spm.SentencePieceProcessor(model_file=str(model / 'source.spm'))
    target = spm.SentencePieceProcessor(model_file=str(model / 'target.spm'))
    # Fixed independent text controls plus the three device ASR hypotheses.
    texts = [text for text, _ in SAMPLES + EXTRA_SAMPLES] + [
        'dzień dobry ja masz ich i ma miami', 'o jakie masz ich i o mamie',
        'dobry jakie masz ich i rozmawiamy o polonia']
    jobs = []
    for text in texts:
        ids = [vocab['>>ara<<']] + [vocab.get(piece, vocab['<unk>'])
            for piece in source.encode(text, out_type=str)] + [cfg['eos_token_id']]
        if not 1 <= len(ids) <= 192:
            raise ValueError('unbounded audit input')
        jobs.append({'polish': text, 'ids': ids})
    inputs = {'vocabulary': cfg['vocab_size'], 'pad': cfg['pad_token_id'],
        'start': cfg['decoder_start_token_id'], 'eos': cfg['eos_token_id'], 'samples': jobs}
    with tempfile.TemporaryDirectory(prefix='mnx-decoder-audit-') as temporary:
        file = Path(temporary) / 'inputs.json'
        file.write_text(json.dumps(inputs, ensure_ascii=False))
        subprocess.run(['java', '-Xmx1000m', '-cp', classpath,
            'mnstudio.apps.mnstreamx.data.caption.direct.DecoderBufferAudit',
            str(model.resolve()), str(file), str(report.resolve()), str(rounds)], check=True)
    result = json.loads(report.read_text())
    if not result['all_tokens_and_rejections_equal']:
        raise ValueError('token parity failed')
    result['host'] = {'system': platform.system(), 'machine': platform.machine(),
        'sentencepiece': spm.__version__}
    result['samples'] = []
    for job, decoded in zip(jobs, result['runs'][0]['samples']):
        result['samples'].append({'polish': job['polish'], 'ended': decoded['ended'],
            'rejected': decoded['rejected'], 'steps': decoded['steps'],
            'candidate_arabic': target.decode([reverse[i] for i in decoded['ids']])})
    result['summary'] = {}
    for mode in ('baseline', 'reused'):
        runs = [r for r in result['runs'] if r['mode'] == mode]
        measured = [r['javaAllocatedBytes'] for r in runs if r['javaAllocatedBytes'] >= 0]
        result['summary'][mode] = {
            'median_ms': statistics.median(r['elapsedMs'] for r in runs),
            'range_ms': [min(r['elapsedMs'] for r in runs), max(r['elapsedMs'] for r in runs)],
            'median_java_allocated_bytes': statistics.median(measured) if measured else None}
    report.write_text(json.dumps(result, ensure_ascii=False, indent=2)+'\n')
    print(json.dumps({'status': result['status'], 'summary': result['summary']}, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--model', type=Path, required=True)
    parser.add_argument('--classpath', required=True)
    parser.add_argument('--report', type=Path, required=True)
    parser.add_argument('--rounds', type=int, default=3)
    args = parser.parse_args()
    run(args.model, args.classpath, args.report, args.rounds)