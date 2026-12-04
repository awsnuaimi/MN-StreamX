# Grammatical context in direct PL→AR captions — Phase 17

## Reproduced failure

The uploaded live policy split recognized text at 12 words or 100 characters. This can separate a subject from its verb before translation. Preserving native speech endpoints in Phase 16 did not remove this additional split.

The pinned published model was exercised with this controlled source:

```text
Jutro po śniadaniu w naszym nowym dużym budynku szkolnym moja kochana mama znajdzie salę.
```

| Input treatment | Actual Arabic output |
| --- | --- |
| Legacy first chunk, ending at `mama` | غداً بعد الإفطار في بنايتنا الكبيرة الجديدة للمدرسة أمي العزيزة |
| Legacy second chunk, `znajdzie salę.` | سيجد غرفة عمليات |
| Whole source, one input | غداً بعد الإفطار في بنايتنا الكبيرة الجديدة للمدرسة أمي العزيزة ستجد غرفة عمليات |

The combined legacy result contains `أمي العزيزة سيجد`; the intact input produces `أمي العزيزة ستجد`. The same agreement difference was reproduced with lowercase text and no punctuation, resembling ASR output. The father control retains a masculine verb in both treatments. This demonstrates a mechanism; it does not reconstruct the user's original audio or establish the cause of every observed subtitle.

The complete result still over-specifies `salę` as an operating room despite the school context. Correct agreement is not a guarantee of correct meaning.

## Changes

- `DirectLivePolicy` retains recognizer newline boundaries and its existing sentence-ending punctuation rules, but removes the arbitrary 12-word/100-character cuts. The outer 2,000-character input bound remains.
- `DirectTextInputs` tokenizes complete inputs before any ONNX graph is opened. The existing supported budget is at most 192 input IDs, including the language prefix and EOS. This is the application's budget, not the model's intrinsic maximum position count.
- An over-budget input is rejected independently through the live rejection callback. It is never cropped into a different sentence. Original input indices survive rejection, so the valid neighbours retain their own result slots. Strict lab calls without a rejection callback still fail explicitly.
- The decoder output ceiling remains 48 tokens, adaptive batches remain at most three inputs, and the live RSS limit remains 384 MiB. Existing deadline, memory checks, repetition rejection and graph/tensor ownership remain in place.

This changes input preparation for the existing live direct Polish-to-Arabic route. It does not activate the experimental resident kernel, change model weights, add an Arabic rewrite dictionary, or wait for future speech. Replacing masculine verbs whenever a feminine noun appears would corrupt examples such as `أمي قالت إن أبي سيجد القاعة`.

## Remaining model errors

The audit includes 44 controlled gender, number, person and context probes. References are illustrative translations, not exact-match answer keys. All 44 probes completed, but completion is not an accuracy score.

| Complete Polish input | Actual model output | Observation |
| --- | --- | --- |
| `Moja mama jest gotowa.` | أمي مستعدة | Feminine agreement preserved in this example. |
| `Moje siostry są nauczycielkami.` | أخواتي معلمات | Explicit feminine plural preserved in this example. |
| `Te kobiety znajdą salę.` | هؤلاء النساء سيجدون غرفة العمليات | Masculine plural verb despite an explicit female subject, plus an unsupported operating-room interpretation. |

The third example fails even without the legacy split. The patch therefore addresses a demonstrated context-loss bug, not all grammar or hallucination. Some Polish plural forms and unvocalized Arabic forms require context; the audit does not automatically label every alternative output as wrong.

Residual failures require comparing original and quantized weights and decoding choices on reviewed contrastive examples. A replacement model or decoding policy should be accepted only after agreement and meaning review and TV memory/throughput measurements. A grammatical-looking sentence can still mistranslate the source. Increasing playback delay or adding a grammatical polish stage does not establish semantic fidelity.

## Validation and practical limits

- 41 targeted JVM tests passed. They cover complete-context input, boundaries, independent rejection, original result indices, supported budgets, decoder selection and existing model/package policies.
- The production engine, its real graph/tokenizer/storage dependencies and the tests compiled with Kotlin 1.9.24, Android SDK 35, JVM target 17, `-no-jdk` and `-Werror`. This was a targeted source compilation, not a complete Android Gradle build.
- Actual text inference used the published archive, SHA-256 `3e723e421b8a7a2c3b9cb94bb1121418b338b073df9c7c27ec1d4be6df7c594c`, verified against its pinned asset manifest. Runtime: Linux CPU, ONNX Runtime 1.23.2, SentencePiece 0.2.0, NumPy 1.26.4. Model revision: `0284a0a28fef5f4a87984e1887a6fd64cdb58604`.
- Four long-context comparisons cover mother/father inputs with written and ASR-style punctuation. These are controlled text probes, not recordings, a representative corpus, or measured TV accuracy.
- No full APK build, live-audio test or TV memory/latency test was performed here. No translation speed improvement is claimed.

Longer intact inputs may take more time. Inputs that exceed the supported input budget, fail the deadline or fail to produce EOS within the output budget can leave gaps under the existing publication policy. Removing an artificial cut cannot recover dropped audio, repair ASR errors, restore context across forced recognition-group boundaries, or determine an unstated subject's gender.

## Apply and reproduce

Replace the supplied existing files and add the supplied new files at their exact repository paths. Keep the existing Phase 16 boundary and repetition changes. Build with the normal Build APK workflow; the new live input policy applies after installing that APK. No new model download or root-lab preparation is required for this patch.

With the project's direct-translation Python dependencies and the verified model folder:

```bash
python tools/direct_translation/audit_grammar_context.py --model /path/to/verified-model --report /path/to/grammar-context-audit.json
```

The report deliberately records raw controlled outputs and has no automatic grammar-accuracy percentage. Ordinary app diagnostics remain content-free; this patch does not add live transcripts to the diagnostic journal.