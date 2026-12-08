# Caption lab work profile — Phase 31

## Purpose

The current fixed-text resident control passed parity but took 30,445 ms, compared
with the previous 28,846 ms. The combined control took 18,128 ms for 18,000 ms of
synthetic audio (`combined_rtf=1.0071`), with two accepted translations and one
repetition rejection. The earlier combined run accepted three and took 20,237 ms.
Those differing recognized inputs/outcomes prevent attributing the full timing
difference to buffer reuse. Both the speed and full-acceptance requirements remain
unmet. The isolated combined run stayed below its RSS/PSS limits.

This patch adds bounded measurements to the existing lab so the next engineering
change can target measured cost. It is not a throughput or language-quality fix.
It does not activate playback captions or change any gate, limit or trained value.

## Report fields

Completed experiment reports add `work_profile` with `schema=1`, `instrumented=true`,
`clock=nanoTime`, `cpu_clock=threadCpuTimeNanos`, `current_thread_only=true`,
`inclusive_scopes=true`, `workers_can_overlap=true`, and a bounded `regions` array.
An exception that returns through normal cleanup also exports available aggregates.
A native process crash or forced kill can lose the unsaved profile; absence does
not mean zero work.

Every region contains its fixed `scope`, `calls`, `failures`, `wall_samples`,
`wall_total_ms`, `wall_max_ms`, `cpu_samples`, `thread_cpu_total_ms` and
`thread_cpu_max_ms`. Durations include failed calls. `failures` counts thrown work
exceptions, including cancellation; a normal per-utterance rejection remains a
normal returned outcome and stays in the existing rejection counters.

| Scope | Measured region |
|---|---|
| `ASR_MODEL_LOAD` | Vosk model/recognizer construction, outside the combined workload timer |
| `ASR_ACCEPT` | Native recognizer accept call and result parsing |
| `ASR_FINISH`, `ASR_RESET`, `ASR_BOUNDARY` | Recognizer lifecycle/endpoint calls, only when invoked |
| `ASR_CHECK` | Speech-worker memory/admission checks |
| `MT_ENGINE_SETUP` | Text runtime/session or tokenizer construction, before inference |
| `MT_BUFFER_SETUP` | Lazy reusable input/logit workspace construction |
| `INPUT_TOKENIZE`, `OUTPUT_DECODE` | Source encoding and target decoding through the tokenizer |
| `MT_GRAPH_OPEN` | Graph lease/load, including paging and its nested checkpoints |
| `ENCODER_RUN` | Native encoder session run |
| `FIRST_DECODER_RUN`, `CACHED_DECODER_RUN` | Native decoder session run, including JNI output wrapping |
| `LOGITS_COPY` | Copy into the reusable heap scratch |
| `TOKEN_SELECT` | Unchanged greedy selection and repetition-intervention decision |
| `MT_CHECK` | Text-worker memory checkpoints, including lock/measurement/persistence work |
| `SETUP_CHECK` | Other initialization and cleanup checks |
| `MT_POLL_WAIT` | Queue polling, including idle waits when no text is ready |
| `MT_QUEUE_AGE` | Recognizer endpoint emission to worker dequeue, in the same wall-clock domain |
| `MT_JOB` | Entire text job/group, including its nested operations and reporting callbacks |
| `MT_PARK` | Existing weight-page parking calls |

## Interpretation limits

Scopes are inclusive. For example, `MT_CHECK` can be inside `MT_GRAPH_OPEN`, and
graph/native/tokenizer work is inside `MT_JOB`. Speech and text workers overlap.
Their totals must not be summed to reconstruct end-to-end delay or subtracted from
`combined_wall_ms` to manufacture an adjusted RTF. Some setup/cleanup scopes also
lie outside that combined interval. Existing timers and real RTF qualification
remain unchanged and include instrumentation executed within their intervals.

CPU time covers only the calling thread, not every possible native worker. Wall
time includes scheduling, blocking and I/O. Wall minus current-thread CPU is not
an exact lock, network or disk-wait measurement. `MT_CHECK` does not distinguish
its mutex wait from PSS sampling or synchronous report saving. These measurements
locate expensive regions; they do not prove a specific hardware or server fault.

If `wall_samples < calls`, some wall intervals were unavailable or invalid rather
than measured as zero. `cpu_samples=0` means no valid CPU measurement; it does not
establish zero CPU consumption. Queue-age regions intentionally have no CPU samples.
Uncalled scopes are omitted. `MT_QUEUE_AGE` is not subtitle age or display latency:
this fixture is still submitted without real-time sleeps and does not play video.

## Ownership and scope

The collector retains one numeric aggregate per enum value, not events, audio,
transcripts, URLs, exception messages or thread identifiers. Counter updates are
serialized; clock reads and the work itself occur outside the aggregate lock.
Export copies a snapshot before taking the existing report lock. Export happens
after the text worker is joined. No per-token JSON or disk writes are added.

Only the root experiment opts in. Existing playback callers retain the original
constructor signatures and pass no profile; those paths do not read profiling
clocks or update counters. The same operations still execute exactly once, including
nullable queue/recognizer results. Exceptions keep their original identity.
The FIFO still holds two entries; a small monotonic emission mark accompanies
each queued segment without changing PCM, media times or publication decisions.

Weights, graph math, selection/tie-breaking, repetition rejection, PCM fixture,
queue capacity, model ownership, joining, deadlines, RSS/PSS limits and cadence,
and the 0.8 RTF gate are unchanged. Existing semantic/grammar errors remain possible.
Profiling itself has cost. This patch makes no claim of faster or more accurate
captions. No player/recovery, S5/S5.1/S5.2, C++ or CI file is modified.

## Validation and the next TV action

43 production Kotlin files compiled against SDK 35 signatures and ORT Android
1.23.2, with Kotlin 1.9.24, JVM target 17 and warnings as errors. The unchanged
archive-reader Java source also compiled to target 17. Tests compiled separately.
87 tests passed, including nine real JNI buffer tests executed with desktop ORT
1.23.2, an enabled-profile native choice check, prior constructor signatures, exact
exception/cancellation propagation, null results, broken clocks, nanoTime wrap,
inclusive scopes, overflow, concurrent updates, report bounds and unchanged
continuous-stream segments/PCM coverage.

The JNI fixtures are synthetic small graphs. Full translation-model inference,
Vosk native inference, Android CPU-clock execution, full Gradle/APK/lint and TV
playback were not run locally for this patch. These require the device/build checks.

Apply all nine supplied files, build with the usual CI command and install the APK.
Keep the existing models/store and saved successful control 3. Stop playback and
captions, open a fresh lab process, and run test 5 once. Share the complete JSON,
including `work_profile.regions`, timing, memory and rejection/input totals.
Tests 1–4 do not need to be rerun for this measurement step. Keep button 6 disabled.