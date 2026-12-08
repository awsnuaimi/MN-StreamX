# Caption decoder buffer reuse — Phase 30

## Device evidence

The supplied resident text control completed all 12 fixed sentences in four groups.
It reported `parity_with_serial=passed`, 28,846 ms translation work versus the saved
45,448 ms serial control, and process RSS HWM 190,900 KiB (186.4 MiB), below its
384 MiB limit. This is about 36.5% less translation time for that control, not a
measurement of live speech throughput or subtitle display delay.

`group_elapsed_ms` is cumulative from each group's start to a sentence callback.
Do not sum all twelve callback times or describe each as an independent inference
duration. Their final group values are approximately 5.543, 7.791, 6.763 and 8.729 s.

Parity certifies reproduction of the existing decoder, not linguistic accuracy.
For example, `Dzisiaj będzie padał deszcz.` was rendered as `ستمطر الليلة`, changing
"today" to "tonight". This patch does not change learned weights, insert a sentence
dictionary, repair Arabic grammar or claim to correct that semantic error.

The latest speech/translation control still took 20,237 ms for 18,000 ms of synthetic
audio (`combined_rtf=1.1243`). The existing admission threshold remains 0.8. Lower
PSS-probe overhead did not establish sufficient combined throughput.

## Implementation

ORT Java 1.23.2's `OnnxTensor.getFloatBuffer()` allocates a new heap FloatBuffer and
copies the tensor into it. DirectLabEngine previously called it for every decoder
step. It also constructed and closed a new one-token input tensor each step.

`DirectDecoderBuffers` lazily creates two fixed-shape tensors per engine: INT64
`input_ids` of shape [1,1], and FLOAT `logits` of shape [1,1,vocabulary]. Both use
caller-owned direct buffers. Inference pins only the logits output; all other model
outputs, including every encoder/decoder cache, remain ordinary Result-owned values.
A reusable heap scratch receives one bulk copy of the logits before the unchanged
MarianGreedySelection chooses a token and detects repetition intervention.

The workspace holds about 508 KiB of buffer payload at the pinned 65,001-entry
vocabulary, plus object overhead, for the engine's lifetime. This is not a measured
peak-RAM reduction or a 95% RAM saving. Internal ORT allocations still occur.

ORT Results do not own pinned outputs. Closing an earlier Result therefore leaves
the workspace available. Older logits intentionally change at the next inference;
the engine reads only the current step's logits. Earlier cache tensors stay separate
and alive until their original owners close. A failed selection closes that run's
Result. Engine teardown closes the workspace after all group Result owners, then
the tokenizer. Concurrent use/closure fails before touching in-flight native state.

No graph operator, weight, tokenizer ID, greedy tie-break, EOS/input/token ceiling,
repetition filter, RTF gate, RSS/PSS limit, paging policy, thread setting, C++ source,
live recovery code or CI setting is changed. The reusable workspace also applies to
the existing serial DirectLabEngine callers; no backend is enabled automatically.
Root-lab reports add `decoder_io_policy=reused-token-pinned-logits-v1`.

## Validation

- 41 production Kotlin files compiled against Android SDK 35 signatures and
  onnxruntime-android 1.23.2, with Kotlin 1.9.24, JVM target 17 and warnings as errors.
  The unchanged Java archive-reader dependency also compiled to Java 17 bytecode.
- Production and tests compiled in separate modules. 62 tests passed, including eight
  actual JNI ownership/buffer tests from androidTest, executed against desktop ORT
  1.23.2. Other tests retain selection, strict rejection, bounded inputs and memory rules.
- The exact pinned model archive and every asset were verified. Three interleaved
  baseline/reused rounds over 15 inputs produced identical token histories, EOS
  decisions and repetition rejections, using real ORT Java/JNI inference. Inputs were
  the twelve fixed Polish controls plus three supplied device ASR hypotheses.
- Median Java allocation during those 15-job host runs fell from 35,182,800 to
  1,728,736 bytes (about 95.1%). This counter excludes native allocation, RSS and PSS.
- Median host times were 1187.4 ms baseline and 1149.4 ms reused. Their ranges overlap:
  1173.2–1217.0 ms and 1145.6–1338.4 ms. This small, noisy host comparison does not
  establish a consistent throughput gain or predict a television speed-up.

The host audit uses the original graph files in already-loaded sessions, sequential
text jobs and one thread. It does not execute the Android shared-weight paging
runtime, Vosk, grouped app pipeline, real live audio or playback. Passing host JNI
tests is not an Android device test. No full Gradle APK/lint build ran locally.

## Apply and evaluate on the TV

Apply the seven supplied repository files. Existing DirectLabEngine and
RootCaptionExperiment are replaced; the helper, device test, two host audit tools
and this guide are new. No model download or shared-store rebuild is required.
Run the normal GitHub verification/build and install the APK.

Stop playback and captions. Open a fresh root-lab process and run test 3. Check its
`decoder_io_policy`, `parity_with_serial` and memory/timing result. If parity differs
or the run stops, share that report and stop evaluation there. Otherwise close the
lab, reopen it in a fresh process, run test 5 and share both reports. Do not treat
the host allocation reduction as permission to bypass the existing live gate.

## Reproduce the host comparison

Use the unmodified verified model archive, SentencePiece 0.2.0, Kotlin 1.9.24, Java
17 or newer, ORT desktop 1.23.2 and Gson 2.11.0. Compile the following production
files and the audit in one host module (no Android native binaries on its classpath):

- `MarianGreedySelection.kt`
- `direct/DirectLabPolicy.kt`
- `direct/DirectLabBundle.kt`
- `direct/DirectTranslationRejected.kt`
- `direct/DirectDecoderBuffers.kt`
- `tools/direct_translation/root_engine/verify_decoder_buffers.kt`

The first five are under `app/src/main/java/mnstudio/apps/mnstreamx/data/caption/`.
The host classpath must include the resulting classes, Kotlin stdlib, Gson and ORT
desktop. Then run:

```bash
python tools/direct_translation/root_engine/audit_decoder_buffers.py \
  --model /path/to/verified-pl-ar-model \
  --classpath /path/to/host-classes:/path/to/kotlin-stdlib.jar:/path/to/gson.jar:/path/to/onnxruntime.jar \
  --report /path/to/decoder-buffer-audit.json --rounds 3
```

The new Android JNI test class can also run on a supported test device through the
normal instrumentation runner. Its embedded synthetic ONNX fixtures do not use or
replace translation weights. The package includes the actual host audit and compile/
test results so the measured claims and their limits can be reviewed.