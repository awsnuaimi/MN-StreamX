# Phase 22 — Explicit resident live-caption trial

The default Polish → Arabic route is unchanged. This adds a **one-session opt-in trial** in the existing isolated caption service. It connects the resident ASR and MT owners to real player PCM. It does not change model weights, repair arbitrary Arabic grammar, validate meaning, or identify speakers.

## Evidence available before this change

The supplied `continuous-budgeted` report completed with 18,000 ms of synthetic PCM, 8,558 ms combined work after initialization, RTF 0.47544, one speech-model load, no PCM gaps and no utterance queue loss. This was an unpaced synthetic fixture with pauses, not a sustained live-video test.

| Measurement | Supplied result | Trial limit |
| --- | ---: | ---: |
| Process RSS high-water mark | 432.625 MiB | 448 MiB |
| Peak sampled PSS | 319.273 MiB | 352 MiB |
| RSS margin | 15.375 MiB | — |

`accepted` means decoder/policy acceptance. It is not a correctness score. The first accepted output added “dirty animals” absent from its recorded Polish input. That semantic problem remains. Synthetic ASR output is not a reference transcript for evaluating real-program quality.

## Runtime changes

- One Vosk model/recognizer, one shared weight mapping, and three persistent ONNX sessions per trial. One speech worker and one translation worker, each with single-thread inference.
- Native endpoints remain independent utterances. Capture-window boundaries do not finalize sentences. Silence endpoints do not establish speaker identity.
- Two utterances may wait for translation. Queue overflow stops the trial rather than replacing queued dialogue to improve apparent speed.
- Each translated utterance is published as soon as ready; there is no batch wait or fixed 2.5-second display slot. The most recent due cue is visible. Rapid speech may replace a cue before its full reading period; there is no claim of diarization or complete human readability.
- After a PCM discontinuity, the recognizer resets and queued/in-flight results from the previous epoch cannot publish. Positive missing intervals, resets and obsolete-result counts are measured. PCM capture loss remains visible in existing `DIRECT_INPUT_TOTAL`/`DIRECT_DISCARD_TOTAL` measurements; it is not proof of improved throughput.
- All cue timestamps use `nanoTime` consistently with the overlay. Explicit cue expiry bounds reading time; future cues do not hide an earlier due cue.
- Cooperative checks bound translation work to 12 seconds, a speech window to 8 seconds, utterance duration to 8 seconds, pending/result age since speech end to 4 seconds, and absent PCM to 12 seconds. Exceeding these limits stops the experiment. These are vetoes, not promised latency.
- RSS/HWM, sampled PSS and Android memory pressure are checked independently. The 448/352 MiB limits apply only to this explicitly enabled trial. Checks occur at safe native boundaries and cannot prevent every transient allocation or OS kill. Current-process PSS probes are throttled to approximately 250 ms, except projected admissions.
- Structured cancellation joins translation work before Vosk, tokenizer, sessions or tensors close. The activation flag is consumed **before** native owners open, preventing a native-crash restart loop. The next caption start returns to the established serial route unless explicitly rearmed.

## Activation and test on the TV

1. Install the successful build containing all Phase 22 files. Stop generated captions before opening the root-caption lab.
2. Existing successful `resident-control` parity and the supplied successful `continuous-budgeted` report make activation available. Do not repeat synthetic tests just to wait five minutes. If files/control reports were removed, prepare and complete the controls again.
3. In the root-caption lab select **6. Einmaligen kontinuierlichen Live-Test aktivieren**, then close that screen.
4. Open a Polish-speaking channel and start generated Arabic captions. Stay on that channel for **5–10 minutes**, preferably with uninterrupted conversation, short replies and natural pauses. This is a useful first observation, not a long-term stability guarantee.
5. Note approximate lag, missing dialogue, mixed replies, wrong meaning/grammar, video stutter, and any stop message. If the experiment stops early, share the report immediately; waiting will not resume it.
6. Export the **normal application diagnostics**, not only another synthetic root-lab JSON. Opening diagnostics can stop playback/captions, so export after the observation period. The last measurements remain available.
7. Activation is for one caption start. A channel change, caption restart or crash may end that session. To repeat the trial, explicitly arm option 6 again. Option **7. Live-Test deaktivieren (serieller Betrieb)** clears an unused activation; stop/restart captions to end a currently running trial.

## Reading the new measurements

| Entry | Meaning |
| --- | --- |
| `RESIDENT_ROUTE` | A resident trial started; a recent event that can roll out of the ring buffer |
| `RESIDENT_MEMORY` | Current RSS/PSS, RSS HWM, peak sampled PSS; MiB integers |
| `RESIDENT_GUARD` | Fixed reason for a memory refusal |
| `RESIDENT_LAG` | Age since recognized speech start and MT time for a recent accepted utterance |
| `RESIDENT_WORK_TOTAL` | Consumed audio duration and work intervals, including failed MT calls; speech/text intervals overlap and must not be added as wall time |
| `RESIDENT_CUES_TOTAL` | Attempts, policy-accepted, policy-rejected and queue-overflow count |
| `RESIDENT_FLOW_TOTAL` | Discontinuities, positive missing PCM intervals and obsolete results |
| `RESIDENT_AGE_TOTAL` | Maximum age since recognized speech start/end for accepted results |
| `RESIDENT_STOP` | Controlled failure class; the existing failure entry gives the stage |

Ages use the latest player position delivered with PCM, usually in two-second windows. They are approximate publication measurements, **not an on-screen timing measurement**. Source word timestamps are estimates from ASR. Silence, rejected translations and capture losses must be considered alongside the counters. Diagnostics contain fixed categories and numeric data only, not Polish/Arabic dialogue or channel information.

## Validation and limits

Targeted Kotlin compilation uses the project's Kotlin 1.9.24 compiler, Android SDK 35 signatures, JVM target 17, `-no-jdk` and `-Werror`. It includes the modified service, wire, activity and runner sources. The unchanged `CaptionWorker` qualifier is copied verbatim for this targeted compile; unrelated Hilt providers and generated annotation-processor sources are outside this check. Plain JVM tests cover activation, PCM continuity, cancellation, queue pressure, epoch invalidation, latency, expiry and diagnostic filtering, along with existing caption tests.

This environment did not assemble a complete APK, execute Gradle lint/kapt, run Android Robolectric/Compose UI tests, or play live audio/video on the TV. GitHub Actions and the real TV trial are still required. Test counts and tool outputs are in the delivery archive's `validation/` directory.