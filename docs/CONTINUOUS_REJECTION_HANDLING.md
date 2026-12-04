# Continuous root-lab rejection handling — Phase 21

## Device result

The supplied `continuous-budgeted` run reached `decoder_with_past_model.onnx`, then stopped with `IllegalStateException` before any accepted sample was published. Recorded RSS HWM was 432,860 KiB (422.71 MiB), below 448 MiB; peak sampled PSS was 315,849 KiB (308.45 MiB), below 352 MiB. No checkpoint contains a memory refusal. Android's low-memory flag was false at the persisted checkpoints.

These observations locate a different failure from the earlier admission refusal. They do not prove that the entire combined workload fits, because the run stopped early. `IllegalStateException` alone cannot distinguish a rejected output from a decoder wiring fault. The report also recorded 83 PSS probes taking 1,238 ms in total; that is measurement cost, not a duration to subtract from the failed run as if it were a TV speed improvement.

## Native host reproduction

The exact uploaded synthetic PCM fixture was reconstructed using its signed-8-bit interpolation and PCM16 conversion, repeated three times and submitted in 100 ms chunks. The pinned Polish speech-model ZIP was verified against SHA-256 `c4cd16498ea544f446f9e9a55cbd602b71cfe5a2b6f2b0834d81e1b6fce15f0d`. The published translation archive was verified against SHA-256 `3e723e421b8a7a2c3b9cb94bb1121418b338b073df9c7c27ec1d4be6df7c594c` and its full asset manifest.

Actual Linux Vosk recognition produced three endpoint texts. The first, `dzień dobry ja ma ich i ma miami`, triggered the existing first strict repetition-intervention rejection in actual translation inference. The other two were accepted by the existing completion/script/repetition policy. Acceptance is not a judgment of semantic correctness.

| Policy applied to the same three recognized inputs | Attempts reached | Accepted | Rejected |
| --- | ---: | ---: | ---: |
| Stop at first rejected utterance | 1 | 0 | 1 |
| Record rejection and continue | 3 | 2 | 1 |

The same per-input outcomes were reproduced with the original graphs and with the paged shared-weight resident runtime. All 100 external initializer buffers remained zero-copy, using the same 111,149,056-byte shared store. No trained weights, vocabulary IDs, decode selection, thresholds or limits were changed to obtain acceptance.

The host uses Vosk Python 0.3.45; the Android dependency is 0.3.47, on a different architecture/platform. Thus the exact TV transcript and exact TV exception are still unproven. The reproduction establishes a concrete failure mechanism in this workload and code, not that every device failure has the same reason. ASR and translation were run sequentially for diagnosis on the host. This is not a concurrent throughput, Android memory, live audio or caption synchronization benchmark.

`DirectHybridFixture.TEXT` is a fixed independent text job. It is not a gold transcript of the embedded audio; a mismatch against it must not be used as an ASR accuracy score.

## Failure in the experiment's behavior

The live direct translator already supplies an `onRejected` callback. The continuous root experiment instead called the strict `DirectLabEngine.translate` overload with no rejection callback. Repetition intervention, lack of EOS or absence of Arabic output therefore raised a generic `IllegalStateException`. The entire translation worker stopped at the first such output, preventing later utterances from being evaluated.

Keeping a strict policy for fixed-text parity controls is appropriate. Treating every expected per-utterance rejection as a fatal stream failure is not appropriate for the continuous experiment. The supplied host result reproduces exactly that distinction: the first rejection suppresses otherwise reachable later outputs.

## Changes

- `DirectTranslationRejected` assigns fixed typed codes to strict repetition, missing-EOS and non-Arabic rejections. Strict text controls continue to fail on these cases.
- Fatal decoder wiring problems receive separate fixed codes for missing outputs, wrong output types, missing encoder/cache state and input-schema mismatch. They remain fatal.
- `RootTranslationAttempt` requires exactly one accepted or rejected callback per utterance. Unknown rejection codes, duplicate/missing outcomes, cancellation and unexpected exceptions do not become successful results.
- The continuous experiment supplies `onRejected`, counts the rejected utterance, leaves its text unpublished and continues to later queued utterances. No repeated candidate is forced through the guard.
- `samples` still contains accepted outputs only. `translation_rejections` contains fixed reasons, source character counts, source times and attempt durations, without rejected transcript text. Accepted/rejected sample rows are capped at twelve each; totals and omitted-row counts remain explicit.
- `translation_attempts`, `translated_utterances`, `rejected_utterances`, `translation_rejection_counts` and `translation_outcome` describe the results. A mixed run is labelled `partial`; no recognized input or all-rejected input cannot finish as a successful experiment.
- Actual consumed audio, `speech_input_completed`, timing and counts are retained when a worker fails. Failed engine-attempt time remains in translation work intervals. The worker is still joined before Vosk, mappings or sessions are closed.

This changes continuous root-lab stream handling and error classification. It does not activate the resident backend in live playback, improve learned translation quality, recover rejected speech or prove reduced TV latency. The Phase 20 RSS/PSS limits, repetition guard, output ceiling, PCM fixture, queue capacity and original model math remain in place.

## Validation

- 63 targeted JVM tests passed across eight classes. They cover continuing after the first rejection, all-rejected/no-speech failure, fixed error codes through async wrappers, fatal wiring errors, cancellation, callback protocol invariants, the existing memory profiles/sampling and continuous PCM behavior, and greedy decoding guards.
- 89 actual production Kotlin files compiled with Kotlin 1.9.24 against Android SDK 35, JVM target 17, `-no-jdk` and `-Werror`, with the actual Java archive-reader source resolved. The activity, experiment, engine, guard and their actual dependencies were included.
- Six existing native-host shared-store tests passed, including real-graph output equality and zero-copy initializer checks.
- The new host audit executed actual Vosk and ONNX inference using the pinned models and the paged shared-store implementation. Original/resident outcomes matched for the recognized inputs and independent text control.
- No full Gradle APK build, Android native run or TV playback test of this patch was performed here. The exact device stop reason still requires the updated device report.

## Apply and evaluate

Keep Phases 17–20 and apply the supplied nine full files. Build and install the new APK, then run the same fifth root-lab experiment in a fresh experiment process after stopping playback and generated captions. No new model download is required on the TV.

Read `status`, `translation_outcome`, accepted/rejected totals, queue drops, consumed audio, timing and both memory peaks together. A completed partial run with two accepted outputs and one rejection is evidence of stream continuation, not full coverage or linguistic correctness. An all-rejected run reports `translation-all-rejected`. Unexpected decoder faults stop with their fixed fault code. None of these outcomes alone establishes a ready live backend.

To reproduce the host audit with ONNX Runtime 1.23.2, ONNX 1.17.0, SentencePiece 0.2.0, NumPy 1.26.4 and Vosk 0.3.45:

```bash
python tools/direct_translation/root_engine/audit_continuous_rejections.py --source /path/to/verified-pl-ar-model --speech-archive /path/to/vosk-model-small-pl-0.22.zip --derived /path/to/host-shared-store --report /path/to/continuous-rejection-audit.json
```

This audit consumes local pinned model files. It does not download replacements or change the TV's production settings.