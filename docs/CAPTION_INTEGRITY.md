# Caption input and decoder integrity — Phase 16

This change fixes two concrete behaviors in the live direct PL→AR route. It does not establish that every incorrect TV subtitle came from these behaviors or that the remaining model outputs are faithful.

## Findings and changes

1. `VoskWindowDecoder.decodeGroup` grouped native endpoint results by PCM window and joined them with spaces. `DirectLivePolicy` then treated that space-joined text as one utterance. Independent responses, negation, or subjects could reach MT as one sentence. The decoder now places a newline at each preserved boundary inside a bucket; the translation splitter respects that boundary. Timed bucket count, PCM coverage, timestamps and existing size ceilings remain bounded. No punctuation or missing words are synthesized.
2. The decoder's repeated-ngram policy can select an alternative token when a higher-scoring token is blocked. Previously the direct engine could publish an utterance after one or two such interventions and rejected only the third. The guard now rejects the utterance on the first strict-score intervention, before that token is appended. Other utterances remain independent. Existing `DIRECT_REJECT reason=repetition` records this rejection. This is a conservative publication policy, not a semantic confidence estimator: valid repeated speech can also be rejected, increasing gaps.

`DIRECT_BOUNDARIES separated=N` counts preserved boundaries within timed buckets. It measures grouping behavior, not recognition or translation accuracy. Diagnostics still contain counts only; live transcript text is not added to the journal.

## Actual pinned-model audit

The published PL→AR archive was checked against its pinned SHA-256 `3e723e421b8a7a2c3b9cb94bb1121418b338b073df9c7c27ec1d4be6df7c594c` and its own asset manifest. Linux CPU inference used ONNX Runtime 1.23.2, SentencePiece 0.2.0 and NumPy 1.26.4.

All 12 existing clean-text control outputs were unchanged by the stricter intervention policy. There were zero interventions and zero rejections in those controls. This does not predict the intervention rate on TV audio.

| Controlled input | Joined input output | Independent input outputs |
| --- | --- | --- |
| `To nie jest prawda` / `Masz rację` | هذا ليس صحيحاً | هذا ليس صحيحاً / أنت محق |
| `Nie wiem` / `Proszę poczekać` | لا أعلم، انتظر | لا أعرف / انتظر |
| `Czy kupiłeś bilet` / `Nie jeszcze nie` | هل اشتريت تذكرة؟ ليس بعد | هل اشتريت تذكرة / لا، ليس بعد |
| `Mam kota` / `On ma psa` | لدي قطة لديه كلب | لدي قطة / لديه كلب |

The first probe demonstrates loss of the second utterance after joining. Four probes do not establish a general accuracy score or a measured reduction in hallucination rate.

A separate clean-text control, `Dzisiaj będzie padał deszcz.`, still produced `ستمطر الليلة`. The input says today and does not specify tonight. The patch intentionally does not rewrite this result into a hard-coded answer. This localizes an error to the installed MT path; it does not by itself separate base-weight quality, quantization effects and decoding behavior.

## Validation and limits

- 37 targeted JVM tests passed, including PCM consumption, timing, cancellation, input limits, decoder selection, and the complete native-endpoint → translation-input boundary flow.
- The changed production sources and tests compiled with Kotlin 1.9.24 against Android SDK 35, JVM target 17, and `-no-jdk`. The host JDK therefore could not mask Android API differences.
- The host audit used the actual model, not fake ONNX outputs. No live audio was available; speech recognition accuracy and end-to-end TV synchronization were not measured.
- Full Android Gradle APK build and TV execution were not performed here.

The serial route still finalizes at group boundaries and still limits long input chunks to 12 words/100 characters with a 48-token output ceiling. This patch preserves boundaries between endpoint results; it does not restore speech discarded before recognition, complete a truncated sentence, or provide continuous cross-group recognition. Preserving an acoustic endpoint also does not guarantee a grammatical sentence boundary.

More independent inputs can increase translation work. The memory limits and model sizes are unchanged, but throughput improvement is not claimed. A rejected chunk produces an empty translation under the existing whole-input publication rule and may leave a visible gap.

The shared resident kernel remains an independent experiment. A working `prepare`/control test is still required before evaluating its ARMv7 co-residency. It does not repair learned MT semantics merely by running faster.

## Remaining root quality work

Correct recognition text, preserved context and video synchronization are separate requirements. To investigate residual clean-text meaning errors, compare the pinned original weights and quantized export on a contrastive set that includes negation, speaker attribution, time expressions, numbers and names. Accept a different export or trained replacement only after semantic review and TV memory/throughput measurements. Neither EOS, Arabic-script output, lexical filters nor self-reported model confidence proves that a translation is true to the source.

Reproduce the included text audit with the repository's existing direct-translation Python dependencies:

```bash
python tools/direct_translation/audit_caption_integrity.py --model /path/to/verified-model --report /path/to/caption-integrity-audit.json
```

Apply the supplied full files, build with the existing Build APK workflow and test normal direct PL→AR captions. The new boundary handling is used by the live serial route as soon as the changed APK is installed; no experimental-kernel switch is needed for these fixes.