# Independent utterance cues in the direct Polish route — Phase 19

## The observed problem and the reproduced mechanism

The user described a question/command from one person and a reply from another being displayed as a single subtitle. Caption latency also remains visible. These are related presentation concerns, but separating text does not make an old caption synchronous with the current picture.

The source after Phases 16–18 still contained this path:

1. Vosk returned two nonempty endpoint results within one PCM window.
2. `VoskWindowDecoder.decodeGroup` bucketed both into one `TimedSpeech`, inserting a newline and extending the bucket's end time.
3. `DirectLiveTranslator` translated the newline-separated inputs independently, then joined their outputs with spaces to satisfy its one-result-per-input contract.
4. `DirectSpeechScheduler` therefore produced one `CaptionCue` for both utterances. The UI received one text block, even though Vosk had supplied a boundary.

This is a demonstrated way for independent utterances to be recombined. It does not establish that the user's exact broadcast had a Vosk endpoint at each speaker change; no recording was measured here.

## Change

`VoskWindowDecoder` now returns one independent `TimedSpeech` for each admitted nonempty endpoint. Its start and end remain separate, even when several endpoints occur within the same two-second PCM window. The existing scheduler can then translate and publish separate cues without changing the model, translation interface, cue serialization or UI.

For example, when the recognizer supplies these two independent results:

| Utterance | Expected presentation unit |
| --- | --- |
| ماذا تفعل هنا؟ اخرج من بيتي. | First cue |
| انتظر قليلًا واسمعني. | Next cue |

The question and command stay together when the recognizer supplies them as one endpoint. The reply remains a different cue when the recognizer supplies a second endpoint. No splitting by word count, invented punctuation, speaker names, genders or alternating speaker numbers is added.

The former Phase 16 newline change protected translation inputs but still allowed the results to be joined for display. This patch removes that window-level combination earlier, where separate timing information is still available. Phase 17's grammatical-context handling remains in place within each utterance.

## Bounded work and diagnostics

The decoder still admits at most six text outputs per speech group, matching the prior maximum number of window buckets. Every PCM sample is consumed even if there are additional endpoints. Endpoints beyond six are counted and omitted; they are never appended to another person's possible reply to hide the overflow. This changes what happens in dense dialogue: the former path could merge excess endpoints into its six buckets, while this path preserves admitted utterances and exposes omissions. It is not a coverage improvement claim.

`DIRECT_ENDPOINTS ready=N,overflow=N` reports admitted recognition outputs and endpoint omissions for that group. `ready` does not mean translated, displayed or correctly attributed to a speaker. `DIRECT_BOUNDARIES separated=N` retains the count of additional nonempty native endpoints within an input window, including observed endpoints beyond the output budget. Both count-only records now pass the worker-to-host diagnostic allowlist. No source/translated transcript or voice identity is added to ordinary diagnostics.

Existing translation batches remain at most three inputs. More separate short inputs can require more work than a smaller number of combined outputs; the exact work also depends on the earlier newline splitting. A successful group can still suffer translation rejection, stale-cue rejection or the existing six-cue presentation queue overflow. The patch does not change those policies or recover omitted speech.

## Endpoint boundaries are not speaker diarization

Vosk's existing adapter provides endpoint text, not a speaker identity. A pause can belong to the same person, and another person can interrupt without a detected pause. If Vosk returns both people's words as one endpoint, this patch cannot reliably separate them. Guessing a new speaker from a question mark, pronouns or sentence meaning would introduce unverified attribution.

Reliable voice-based attribution would require another measured mechanism, especially for interruptions, overlapping speech, music and similar voices. No such mechanism was implemented or benchmarked here. The patch preserves known boundaries and does not claim a speaker-recognition accuracy score.

## Timing limits

Timestamps are approximate PCM-consumption boundaries. The production adapter still does not use native per-word timing. Endpoint detection can include silence, and recognition-group finalization remains unchanged.

The existing presentation queue still schedules readable cues 2.5 seconds apart, with a capacity of six. Separating a combined result can add a reading slot; under load that can increase queue wait or omissions. This patch does not shorten that queue, delay the video, catch up dropped audio or prove subtitle synchronization.

The earlier 19,481 → 8,450 ms speed result came from the resident-kernel text lab. The live serial route does not use that resident kernel. The combined speech/translation lab stopped at memory admission, so it has not yet established a safe live replacement. It would be incorrect to infer a corresponding live latency reduction from the text benchmark.

## Validation

- An integration regression used controlled fake recognizer endpoints and controlled translations with the real `VoskWindowDecoder`, `DirectSpeechScheduler`, `CaptionPipelineState` and `CaptionPresentation`.
- With the uploaded legacy decoder, that regression failed because two endpoints reached translation as one newline-containing input.
- With the patched decoder, it passed: two independent source inputs reached translation, source timing stayed distinct, and the real presentation selector returned the first and then the second cue. The speech working memory was released before translation, and every PCM sample was consumed.
- 84 targeted JVM tests passed across 16 test classes, including streaming PCM, discontinuities, endpoint overflow, scheduler ownership, cue sequencing/serialization, presentation, freshness, latency policy, text budgets and diagnostic-format privacy checks.
- 41 actual production source files, including the modified decoder and Android wire adapter, compiled against Android SDK 35 with Kotlin 1.9.24, JVM target 17, `-no-jdk` and `-Werror`.
- The diagnostic-format tests execute only the pure allowlist parser; Android Bundle/Binder transport was not executed here. Existing Robolectric transport tests remain for CI. Full APK build, native recognition, real-model translation of the example, TV display and broadcast audio were not tested here.

## Apply

Replace the supplied existing files and add the supplied new files at their exact paths. Keep the Phase 17 and Phase 18 changes. Build with the normal Build APK workflow and install that APK to exercise the new live direct-Polish behavior. This patch requires no new model download and does not enable the root-lab runtime.

Evaluate utterance separation and synchronization separately on the TV. Separate blocks demonstrate presentation behavior; they do not prove that the correct person's words are on screen at the same time as that person is speaking.