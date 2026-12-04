# Continuous resident speech/translation: explicit RSS/PSS trial — Phase 20

## Purpose and scope

The live Polish caption route still runs speech and translation serially and releases the speech model before text inference. It also retains the existing caption reading queue. The earlier resident text-lab speedup does not apply to that live route.

The existing root experiment already keeps one Vosk model and the resident translation engine open for its synthetic continuous-speech run. That run stopped at admission before the first translation. This patch adds an explicit fifth experiment with a different memory profile so the resident design can be measured on the TV. It does not reduce model residency, change weights, enable the resident engine in playback, or claim to fix live delay yet.

**This trial raises the isolated experiment's RSS ceiling from 384 to 448 MiB and adds an independent sampled-PSS ceiling of 352 MiB.** The original four experiments and all production caption limits retain their prior behavior. The higher RSS allowance is a real policy change, not a memory saving.

## Reason for a separate experiment

The device's earlier first-translation checkpoint reported:

| Counter | Measured | With 24 MiB operation reserve + 16 MiB growth reserve |
| --- | ---: | ---: |
| RSS | 365.83 MiB | 405.83 MiB |
| PSS | 270.02 MiB | 310.02 MiB |

RSS and PSS use different accounting for shared mappings. The difference is not a new block of free memory and does not guarantee reclaimability. A Java heap limit is a different quantity again. The new trial keeps explicit bounds on both RSS and PSS and continues to honor Android's available-memory threshold and low-memory signal.

At those earlier values, the original profile still rejects projected RSS. The new profile can admit that checkpoint under neutral system pressure. This mathematical admission does not predict the later native peak; native code has not been run with this profile here.

## Implementation

- `RootLabMemoryProfile` selects the new limits only for the exact root-lab mode `continuous-budgeted`. The existing modes and unknown strings retain the standard profile. The production pipeline does not use this object.
- Standard admission delegates to the original `DirectHybridPolicy`. Budgeted admission separately checks current RSS, native RSS high-water mark, sampled PSS, Android pressure, and projected RSS/PSS reserves. It refuses missing or zero PSS rather than ignoring the additional bound.
- `RootPssSampler` avoids reading PSS on every decoder token. It refreshes after 100 ms and at explicit or projected admission checkpoints. It reports sample age, peak sampled PSS, probe count and probe duration. Access is serialized by the existing guard.
- `RootLabGuard` records the new measurements and maintains the existing timeout and stop behavior. New `pss-limit` and `projected-pss` reasons survive Future exception wrappers through the existing content-free error classifier.
- `RootCaptionLabActivity` exposes a German-labelled fifth button and displays the actual profile and both limits. No live-caption setting is changed.
- `RootCaptionExperiment` uses its existing resident speech/translation path for the fifth mode, with the prepared shared weights, successful fixed-text controls, one speech model, one text worker and a two-utterance queue. The PCM fixture, utterance boundaries, workers, queue capacity and model math remain the existing experiment's design.
- A successful continuous run also records `combined_wall_ms` and `combined_rtf`. They cover the synthetic speech/translation work after model initialization and speech-model loading, including draining the text worker. They do not measure screen display, broadcast synchronization or first-start latency.

PSS is sampled, not an instantaneous high-water mark. Native allocations can occur between checks; the stop limits are application checks, not guarantees against an OS termination. The native RSS high-water check remains active. Existing process isolation, joining the worker before closing native resources and one-run-per-fresh-process behavior remain in place.

## What this can establish

Keeping the models open aims to avoid repeating speech-model load/release and translation-session setup for each live work group. The first initialization still costs time. A successful lab run would establish that this exact synthetic run completed under its stated profile. It would not by itself establish sustained TV throughput or permission to enable the path for all devices.

Review these fields together:

- `status`, `stage`, `stop_reason`, and checkpoint `refusal` identify success or the actual stop.
- Nonempty `samples` establish that speech-derived text actually reached translation. A completed run with no samples does not exercise the text workload.
- `audio_ms`, `speech_wall_ms`, `combined_wall_ms`, `combined_rtf`, and `translation_ms` describe this finite synthetic workload. Combined time includes a pipeline-drain tail; its ratio alone is not a steady-state throughput proof.
- `speech_model_loads`, `discontinuities`, `missing_pcm_us` and `utterance_queue_drops` expose model reuse and omitted work. Faster results with dropped utterances are not full-coverage throughput results.
- `peak_sampled_rss_kib`, `process_hwm_kib`, `peak_sampled_pss_kib`, `pss_limit_kib`, `rss_limit_kib`, and probe overhead describe the observed memory/measurement cost. The profile does not include simultaneous playback testing.
- `work_interval_overlap_ms` is overlap of wall-time work intervals. It is not proof of simultaneous CPU execution.

The fixture remains 18 seconds of repeated synthetic Polish speech generated at 8 kHz and upsampled to 16 kHz, submitted without real-time sleeps. It is neither a broadcast recording nor a representative speech-accuracy corpus. No grammar, hallucination, diarization or live-latency improvement is claimed from adding this mode.

## Validation

43 JVM tests passed across six test classes. They cover exclusive opt-in selection, the earlier device checkpoint, independent current/projected caps, Android memory pressure, missing measurements, bounded PSS sampling, exception wrappers, and continuous PCM/endpoint behavior.

87 actual production Kotlin files compiled with Kotlin 1.9.24 against Android SDK 35, JVM target 17, `-no-jdk` and `-Werror`; the compiler also resolved the actual Java archive-reader source. This compilation includes the modified activity, experiment, guard and their actual graph/tokenizer/Vosk/diagnostic dependencies. No test doubles replaced those compile dependencies. Android SDK/API jars are compile dependencies. Native Vosk/ONNX execution and Android lifecycle behavior were not executed here. This was not a full Gradle APK build.

## Apply and run on the TV

Keep the Phase 17–19 changes and apply the supplied ten full files at their exact paths. Build and install the new APK using the normal workflow. There is no new model download.

The earlier prepared store and completed resident-control report are still prerequisites. If those remain installed from the successful tests, only the new fifth experiment is needed:

1. Stop live playback and generated captions, then open the root caption lab in a fresh experiment process.
2. Select `5. Sprache + Übersetzung · RSS/PSS-Test`.
3. Wait for completion or a reported stop, then share that experiment's report.
4. Close the experiment page afterwards, as with the existing modes.

If the run fails a memory bound, the next engineering decision must use that measured stage/peak. If it completes, it still needs output review and repeated workload/playback measurements before integrating the resident path into live captions. The running production captions continue to use their existing backend until that integration is implemented and validated.