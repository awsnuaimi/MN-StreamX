# Root caption lab: first successful controls and stop reporting — Phase 18

## Device reports

These four device reports precede the Phase 17 grammatical-context APK. They must not be used to judge that patch. All four declare `playback_tested=false` and `live_audio_tested=false`.

- `prepare` completed at 22,643 ms at its final checkpoint. The derived shared store now exists; the earlier `prepare-root-store-first` obstruction is resolved for this installation.
- `serial-control` and `resident-control` both completed on the same twelve fixed Polish text inputs.
- `continuous-speech` stopped at the first `translate-utterance` admission, with no translated samples. It was configured for synthetic audio, not broadcast audio. The stopped report does not establish how much audio was consumed or whether sustained overlap works.

| Reported metric | Serial control | Resident control |
| --- | ---: | ---: |
| Translation loop for 12 fixed inputs | 19,481 ms | 8,450 ms |
| Initialization | 920 ms | 3,629 ms |
| Reported `wall_ms` | 20,433 ms | 12,199 ms |
| Process high-water RSS | 315,616 KiB / 308.22 MiB | 267,740 KiB / 261.46 MiB |
| Peak sampled RSS | 311,780 KiB / 304.47 MiB | 267,012 KiB / 260.75 MiB |

The translation-loop time fell by 56.62% (a 2.31× speedup); reported wall time fell by 40.30%. Resident initialization was slower. These are one serial and one resident trial, not a repeated or randomized benchmark and not an end-to-end caption latency measurement. `group_elapsed_ms` is cumulative delivery time within each three-input group; summing those per-sample values would count shared work repeatedly.

`parity_with_serial=passed` means the same twelve output strings were retained, including their errors. It does not measure linguistic correctness. `Dzisiaj będzie padał deszcz.` still became `ستمطر الليلة`: today changed to tonight. `لم أشتري تذكرة` still has a standard-Arabic jussive error; the requested form is `لم أشترِ تذكرة`. The Polish imperative in `Nie otwieraj...` does not itself specify the addressee's gender, so an Arabic feminine imperative alone is not proof of a model error without more context.

The resident report records 111,149,056 shared weight bytes (106 MiB) and 100 zero-copy initializer tensors. These are properties of the shared initializers, not proof that all runtime allocations are zero-copy or that no allocator retention exists.

## Why continuous speech cannot be admitted at this checkpoint

The persisted checkpoint gives current RSS 374,612 KiB, process HWM 376,252 KiB, a 24 MiB requested reserve and `projected=true`. `DirectHybridPolicy` adds a further 16 MiB concurrency-growth reserve:

```text
374612 + (24 + 16) × 1024 = 415572 KiB = 405.83 MiB
limit = 393216 KiB = 384 MiB
```

Current RSS alone is below the limit, but the projected value exceeds it by 22,356 KiB (21.83 MiB). To pass this particular estimate, pre-translation RSS would have to be at most 344 MiB. That is an admission target, not a guarantee of safe later decoder peaks or playback co-residency.

The report does not include Android's `lowMemory` flag or threshold at this point. System-pressure refusal has priority over projected-RSS refusal in the policy. With a neutral threshold and no low-memory signal, the exact reported values reproduce `projected-rss` in a unit test. The projection independently fails regardless; the old report cannot tell us whether `system-memory` was returned earlier.

`Future.get()` wraps a worker failure in `ExecutionException`. The original activity exported only the outer exception's message/class, hiding the allowlisted internal reason. This explains the unhelpful stop label. The report contains no evidence of an Android low-memory kill or a successful combined speech/translation run.

## Patch scope

- `RootLabFailure` walks at most eight distinct causes by identity. It exports only an existing allowlisted reason, preferring the deepest known reason, or an exception class name. It never exports arbitrary exception messages, transcript text or URLs.
- `RootCaptionLabActivity` uses that classifier for `stop_reason`.
- `RootLabGuard` persists the computed `refusal`, Android's `system_threshold_bytes` / `system_low_memory`, and, for projected checks, `growth_reserve_mib` and `projected_rss_kib` in the checkpoint. These are additive fields in the existing report schema.
- Regression tests cover the reported checkpoint, nested Future/Completion wrappers, private-message exclusion, cyclic/deep cause chains and existing memory policy behavior.

This is a diagnostic correction. It does not reduce Vosk residency, change weights, raise the memory ceiling, change the worker schedule or enable the resident kernel in live playback. The four reports are sufficient to establish the current co-residency obstacle; repeating the unchanged failed experiment does not remove it.

## Validation and application

22 targeted JVM tests passed. The new classifier, modified guard, actual admission policies, synthetic fixture and audio input types compiled against Android SDK 35 with Kotlin 1.9.24, JVM target 17, `-no-jdk` and `-Werror`. The activity call-site edit was inspected; this was not a full activity/application Gradle compilation. No APK or TV run of this patch was performed here.

The supplied six repository files are independent of the seven Phase 17 files. Keep the grammatical-context changes; these files address a different path. No replacement model download is needed for reporting changes. The ZIP's `validation` directory is evidence for review, not application source.

The engineering task before live integration is to reduce the combined speech-model and translation working set, then measure the combined synthetic run and later playback memory/throughput. Any approach that changes speech search/model settings also needs accuracy review; trading away recognition quality would undermine the grammatical and semantic work. Language quality still requires separate controlled evaluation of the model/export/decoding path.