"""Pinned native host reproduction of the synthetic fixture and per-utterance rejection.

This is a recognition/decoding-policy audit, not a TV throughput benchmark.
The fixed independent text job is not an authoritative transcript of the audio.
"""
import argparse
import base64
import gzip
import hashlib
import importlib.metadata
import json
from pathlib import Path
import re
import sys
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
from phase3_profiles import Profile, session_options
from phase4_lifecycle import Engine, POLICIES
from publish_model import verify_folder
from shared_store import build, validate
from resident_runtime import ResidentRuntime
from audit import SessionView

VOSK_ZIP_SHA = 'c4cd16498ea544f446f9e9a55cbd602b71cfe5a2b6f2b0834d81e1b6fce15f0d'


class InspectEngine(Engine):
    def __init__(self, source, runtime=None):
        super().__init__(source, POLICIES['split-group3'])
        self.options = session_options(self.ort, Profile(threads=1, arena=False,
            pattern=False, graph='disabled', prepacking=False))
        self.options.add_session_config_entry('session.intra_op.allow_spinning', '0')
        self.options.add_session_config_entry('session.inter_op.allow_spinning', '0')
        self.runtime = runtime
        self.scores = None

    def load(self, graph):
        return SessionView(self.runtime, graph) if self.runtime else super().load(graph)

    def outputs(self, session, feed):
        result = super().outputs(session, feed)
        if 'logits' in result:
            self.scores = result['logits'][0, -1]
        return result

    def step(self, session, state, first):
        super().step(session, state, first)
        allowed = self.scores.copy()
        allowed[[self.pad, self.start]] = -self.np.inf
        chosen = self.eos if state['ended'] else state['history'][-1]
        if float(allowed.max()) > float(self.scores[chosen]):
            if not state['ended']:
                state['history'].pop()  # Kotlin rejects before appending the substitute.
            state['rejected'] = 'repetition'
            state['ended'] = True

    def decode_outcome(self, sessions, text):
        state = self.encode(sessions['encoder_model.onnx'], text)
        self.step(sessions['decoder_model.onnx'], state, True)
        while not state['ended'] and len(state['history']) < state['limit']:
            self.step(sessions['decoder_with_past_model.onnx'], state, False)
        candidate = self.target.decode([self.reverse[i] for i in state['history'] if i != self.pad]).strip()
        reason = state.get('rejected')
        if reason is None and not state['ended']:
            reason = 'no_eos'
        if reason is None and not any('\u0600' <= c <= '\u06ff' and c.isalpha() for c in candidate):
            reason = 'no_arabic'
        return {'polish':text, 'arabic_candidate':candidate,
                'status':'rejected' if reason else 'accepted', 'reason':reason,
                'output_tokens':len(state['history']), 'token_limit':state['limit']}


def fixture_pcm(repo):
    import numpy as np
    code = (repo / 'app/src/main/java/mnstudio/apps/mnstreamx/data/caption/direct/DirectHybridFixture.kt').read_text()
    encoded = re.search(r'private val encoded = """(.*?)"""', code, re.S).group(1)
    raw = np.frombuffer(gzip.decompress(base64.b64decode(encoded)), dtype=np.int8).astype(np.int32)
    if len(raw) != 48000:
        raise ValueError('Unexpected fixture size')
    # Exact signed-8-bit interpolation and PCM16 conversion from the Kotlin fixture.
    pcm = np.empty(96000, dtype='<i2')
    pcm[::2] = raw * 256
    pcm[1::2] = (raw + np.r_[raw[1:], raw[-1]]) * 128
    return pcm


def recognize(repo, archive):
    import vosk
    with archive.open('rb') as stream:
        if hashlib.file_digest(stream, 'sha256').hexdigest() != VOSK_ZIP_SHA:
            raise ValueError('Wrong speech-model archive')
    vosk.SetLogLevel(-1)
    pcm = fixture_pcm(repo)
    with tempfile.TemporaryDirectory(prefix='mnx-vosk-host-') as directory:
        root = Path(directory)
        with zipfile.ZipFile(archive) as source:
            if any(Path(n).is_absolute() or '..' in Path(n).parts for n in source.namelist()):
                raise ValueError('Unsafe speech archive path')
            source.extractall(root)
        model = vosk.Model(str(root / 'vosk-model-small-pl-0.22'))
        voice = vosk.KaldiRecognizer(model, 16000)
        voice.SetWords(True)
        voice.Reset()
        rows, accepted = [], 0
        for _ in range(3):
            for offset in range(0, len(pcm), 1600):
                accepted += 1600
                if voice.AcceptWaveform(pcm[offset:offset + 1600].tobytes()):
                    row = json.loads(voice.Result())
                    row['pcm_end_us'] = accepted * 1000000 // 16000
                    if row.get('text', '').strip():
                        rows.append(row)
        row = json.loads(voice.FinalResult())
        row['pcm_end_us'] = accepted * 1000000 // 16000
        if row.get('text', '').strip():
            rows.append(row)
        del voice, model
    return rows, accepted


def run(source, speech_archive, derived, report):
    verify_folder(source)
    repo = HERE.parents[2]
    asr, pcm_samples = recognize(repo, speech_archive)
    if not asr:
        raise ValueError('Fixture produced no recognition outputs; no translation path tested')
    jobs = [('fixed_independent_text_control', 'Dzisiaj rozmawiamy o pogodzie.')]
    jobs += [(f'asr_{i + 1}', row['text']) for i, row in enumerate(asr)]
    names = ('encoder_model.onnx', 'decoder_model.onnx', 'decoder_with_past_model.onnx')
    baseline = InspectEngine(source)
    sessions = {name:baseline.load(name) for name in names}
    original = [dict(id=name, **baseline.decode_outcome(sessions, text)) for name, text in jobs]
    sessions.clear()
    baseline.close()
    manifest = validate(derived) if derived.exists() else build(source, derived)
    runtime = ResidentRuntime(derived, paged=True)
    try:
        resident = InspectEngine(source, runtime)
        sessions = {name:resident.load(name) for name in names}
        outcomes = []
        for name, text in jobs:
            outcomes.append(dict(id=name, **resident.decode_outcome(sessions, text)))
            runtime.park()
        pointer_checks = list(runtime.pointer_checks)
        sessions.clear()
        resident.close()
    finally:
        runtime.close()
    if original != outcomes:
        raise ValueError('Resident outcomes differ from original graphs')
    if not all(pointer_checks):
        raise ValueError('Initializer buffer copying detected')
    stream_rows = outcomes[1:]
    strict = []
    for row in stream_rows:
        strict.append(row)
        if row['status'] == 'rejected':
            break
    result = {'schema':1, 'kind':'continuous-rejection-host-audit',
              'speech_archive_sha256':VOSK_ZIP_SHA,
              'vosk_host_version':importlib.metadata.version('vosk'), 'android_wrapper_version':'0.3.47',
              'onnxruntime':baseline.ort.__version__, 'fixture_audio_ms':18000, 'pcm_samples':pcm_samples,
              'asr':asr, 'original_outcomes':original, 'resident_outcomes':outcomes,
              'resident_parity':True, 'zero_copy_initializers':sum(pointer_checks),
              'shared_weight_bytes':manifest['weights_bytes'],
              'strict_policy':{'attempts':len(strict), 'accepted':sum(r['status'] == 'accepted' for r in strict),
                               'rejected':sum(r['status'] == 'rejected' for r in strict)},
              'continue_policy':{'attempts':len(stream_rows), 'accepted':sum(r['status'] == 'accepted' for r in stream_rows),
                                 'rejected':sum(r['status'] == 'rejected' for r in stream_rows)},
              'limits':['Linux native ASR differs from Android; the exact device failure is still unproven.',
                        'Real pinned speech/translation weights and shared-resident host inference were used.',
                        'ASR and translation were run sequentially for diagnosis; no concurrent throughput or TV memory test.',
                        'The fixed independent text control is not a gold transcript of the synthetic audio.',
                        'Accepted means policy acceptance, not semantic correctness. Rejected candidates are audit evidence only.']}
    report.write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n')
    print(json.dumps({key:result[key] for key in ('resident_parity', 'strict_policy', 'continue_policy')}, ensure_ascii=False))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source', type=Path, required=True)
    parser.add_argument('--speech-archive', type=Path, required=True)
    parser.add_argument('--derived', type=Path, required=True)
    parser.add_argument('--report', type=Path, required=True)
    args = parser.parse_args()
    run(args.source, args.speech_archive, args.derived, args.report)