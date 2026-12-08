# Caption lab — two-thread translation candidate (Phase 32)

## Evidence and scope

The latest device report completed the 18 s synthetic fixture in 20,943 ms
(`combined_rtf=1.1635`). Speech processing took 15,051 ms and translation calls
took 13,741 ms, with 7,987 ms of overlapping work intervals. The report's inclusive
scopes must not be added together: `ASR_ACCEPT` measured 13,222.807 ms and
`CACHED_DECODER_RUN` 9,221.611 ms; token selection measured only 182.899 ms and
logits copying 8.132 ms. Those decoder and ASR scopes spent nearly all their wall
time on the calling thread's CPU in this one-thread run.

RSS high-water mark was 326,272 KiB (318.625 MiB), below 448 MiB; peak sampled
PSS was 280,018 KiB (273.455 MiB), below 352 MiB. This was an isolated lab run,
not evidence of safe playback headroom. It used synthetic repeated audio, not
live broadcast PCM. All three translations were mechanically accepted; that
does not validate their meaning. The fixture has no reference transcript.

The candidate changes only ORT intra-op thread count from one to two for two
explicit lab modes. It is an experiment, not an enabled live speed upgrade or a
language-quality change. ASR cost remains substantial, so faster MT need not
meet the existing `combined_rtf <= 0.8` live eligibility requirement.

## Modes and reports

| Button | Exact mode | MT intra/inter threads | Memory profile | Required comparison |
| --- | --- | --- | --- | --- |
| 3 | `resident-control` | 1 / 1 | STANDARD | Saved serial control 2, for parity |
| 5 | `continuous-budgeted` | 1 / 1 | BUDGETED | Successful control 3 |
| 8 | `resident-control-2t` | 2 / 1 | STANDARD | Saved serial control 2, for parity |
| 9 | `continuous-budgeted-2t` | 2 / 1 | BUDGETED | Successful two-thread control 8 |

STANDARD remains 384 MiB RSS. BUDGETED remains 448 MiB RSS and 352 MiB PSS.
Current/HWM RSS, sampled PSS, projected reserves, system available RAM, Android
low-memory checks and existing deadlines still apply. Unknown modes get the
standard budget and request one thread; they are not executable experiment modes.

Each lab report now records `mt_intra_op_threads`, `mt_inter_op_threads` and
`available_processors`. The latter is a runtime core count, not measured CPU
capacity. The candidates additionally record `thread_policy=lab-mt-two-threads-v1`.
The `revision` field is the pinned model revision, not the application Git commit.
Normal runtime callers retain the one-thread default. There is still one MT
queue worker and one Vosk owner; ORT may use additional native pool workers inside
a graph call. Inter-op count, no optimizers, no prepacking, no arena/memory pattern,
disabled spinning, paging, weights, greedy selection and rejection rules are retained.

The work profile uses current-calling-thread CPU counters. For the two-thread
candidate these exclude work on ORT's other native threads. A lower caller CPU
number does not prove a reduction in total CPU consumption. Compare actual wall
durations, raw combined RTF, inputs/outcomes, lost-audio counters and memory peaks.
No PSS-check time, poll wait or CPU/wall difference is subtracted from the RTF.

Candidate archives use their own mode filenames. A combined candidate requires
its own completed, current-model, fresh-process text control with matching policy,
reported thread count two and passed serial parity. A one-thread comparison cannot
stand in for it. Candidate comparisons still use the original saved serial reference.
The report reader's existing size limit and privacy rules remain.

## Device sequence

1. Apply every replacement/addition in the patch, run the usual full CI and install
   the APK. Existing prepared weights and controls are retained by a normal update.
2. Stop video and captions. Open the isolated caption lab and run button 8. Share
   its report. It must say `parity_with_serial=passed`. If the serial baseline is
   missing, close/reopen, run button 2, then close/reopen and repeat button 8. If
   parity differs, stop here; do not overwrite the baseline to force a pass.
3. Close and reopen the lab for a fresh process, then run button 9 and share its
   complete JSON including `work_profile`. Do not run video during this test.
4. Compare with a fresh button-5 run under similar device conditions before drawing
   a speed conclusion. Speech hypotheses can vary; a single pair is not proof of
   steady-state throughput. The fixture includes a text-worker drain tail.

No model download or preparation is required again if the existing verified model
and shared store are present. Buttons 6 and 7 keep their existing one-shot live
semantics; candidate results do not replace controls 3/5 and cannot unlock a
two-thread live route. Do not activate 6 on the basis of tests 8/9. This patch
does not alter player/recovery, S5 diagnostics, native source, CI or trained assets.

## Validation and its limits

Kotlin 1.9.24 targeted compilation used Android SDK 35 signatures, ORT Android
1.23.2 and JVM target 17 with Kotlin warnings treated as errors. UI compilation
also used the actual AndroidX core 1.13.1 sharing API and unchanged diagnostic
sources; only the normally generated BuildConfig constant was generated locally.
110 targeted JUnit tests passed. Framework JSON tests ran inside Robolectric
4.14.1 on API 30 and 34, without a desktop org.json runtime replacement.

A Linux x86_64 JNI audit used the actual shared-weight runtime and pinned model,
15 independent text inputs over four interleaved runs (1/2, then 2/1 threads).
All token IDs, EOS decisions and repetition outcomes matched. It used the real
reused decoder buffers, 100 zero-copy initializers and 111,149,056 shared bytes.
The audit injected a no-op page-eviction callback: it does not test native Android
paging, Vosk, the Android tokenizer, TV speed, memory caps or playback coexistence.
The host uses JDK 21; CI uses JDK 17. Full Gradle, lint, APK assembly and on-device
execution have not been performed locally. Their results must not be inferred
from the targeted compilation, unit tests or host parity audit.