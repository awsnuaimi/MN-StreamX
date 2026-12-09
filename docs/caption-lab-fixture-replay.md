# Fixed-fixture translation consistency audit

## Evidence and purpose

Two completed test-10 reports both rejected the first utterance for repetition:
14,494 ms / RTF 0.8052 and 15,144 ms / RTF 0.8413 for 18 seconds of audio.
Each accepted two of three utterances. Neither qualifies for live operation.
The latest run stayed within its memory budgets and reported no PCM gaps or
queue drops. Repeating test 10 again would not expose the rejected source text.

Historical rejection rows contain source length and times, not the actual text.
Some accepted ASR hypotheses also differ between runs. This does not establish
MT nondeterminism, a thread-count bug, a probe-policy bug or an ASR cause.
The synthetic 8 kHz upsampled fixture has no verified gold transcript. The
separate fixed-text controls are not its reference transcription.

Button 11, `mode=fixture-replay-audit`, observes one new synthetic capture and
then translates exactly those recognized strings repeatedly. It diagnoses
consistency, not accuracy or real-time readiness. It never uses player audio.

## Execution and owner lifetime

1. Reuse prepared weights and the saved passed two-thread text control (test 8).
2. Recognize the same 18-second synthetic fixture once while translating with
   two MT threads and test 10's memory-probe policy. A small bounded observer
   retains the emitted strings and terminal outcomes; it does not change the
   ASR segmenter, two-entry queue, input admission or translation decisions.
3. Join the MT worker, close Vosk, engine, vocabulary and resident runtime.
4. Open one replay runtime with one MT intra-op thread, translate every retained
   string three times, park after each attempt, then close all its owners.
5. Open one replay runtime with two MT intra-op threads and repeat the same
   three passes over the same strings. Close all owners before summarizing.

Every attempt uses the existing complete-input tokenizer, weights, greedy
selection, repetition guard, EOS/Arabic checks and token limits. No rejected
input is retried selectively or edited to obtain acceptance. Expected rejections
remain audit data, including an entirely rejected initial capture. Fatal native,
memory, cancellation and protocol errors still stop the experiment.

The capture observer retains at most four source strings of at most 512 UTF-16
code units each, without normalization or truncation. Times must be unique
intervals within the fixture. Missing outcomes (including a dropped queued
utterance), duplicates, invalid intervals, overflow and empty captures refuse the
audit with fixed `fixture-replay-*` codes after capture. The limit affects this
diagnostic observer only, not the existing ASR/translation input limits.

## Memory and time limits

The audit keeps RSS 448 MiB and sampled PSS 352 MiB, Android pressure checks,
250 ms bounded snapshot reuse, PSS freshness at most 500 ms, requested PSS
interval 350 ms, requested periodic monitor interval 100 ms and existing
deadlines (guard 180 seconds; Activity termination 240 seconds). These remain
cooperative checks, not OS-enforced guarantees during native calls.

Each replay owner has a fresh projected 192 MiB admission plus the existing
16 MiB overlap reserve. Each utterance has a projected 24 + 16 MiB check.
Replay graph transitions force fresh projected measurements with 16 MiB growth
reserve and no successful checkpoint row. This bounds report growth without
reusing the graph-transition measurement. Ordinary replay token callbacks keep
the bounded-reuse policy. No deadlines, filters or limits are relaxed.

All phases share one process and HWM. Configurations execute in fixed order
1 then 2, with a new runtime per configuration but not per repetition. Caches,
page residency, native allocation retention and temperature can change during
the run. Owner closure does not force the OS to unmap every Java buffer
immediately. Memory admission can refuse the replay if retained allocations
leave insufficient headroom. There is no forced GC or manual unmap.

This is not a controlled speed or memory comparison between configurations.
Reported timing is diagnostic. Configuration differences are observations,
not proof that thread count alone caused a difference.

## Report contract

- `throughput_qualified=false`, `audit_purpose=translation-consistency`.
- `capture_phase` contains the original capture samples, rejections, counters,
  audio coverage, translation time, combined wall time and capture-only RTF.
  There is no whole-audit `combined_rtf`. Failure reports also label capture data.
- `fixture_inputs` includes the exact synthetic recognized Polish text for
  every attempted input, including a rejected one, source hash, times and
  capture outcome. The text is ASR output, not a gold transcription.
- `replay_rows` has at most 24 rows: input index, thread count, repetition,
  elapsed time, terminal status, rejection reason or accepted output SHA-256
  and character count, and whether it matches the capture outcome. Repeated
  Arabic text is not copied into every replay row.
- `replay_expected_attempts`, `replay_attempts`, `replay_completed` distinguish
  incomplete runs from completed comparisons. There are three repeats per input
  and configuration; three captured inputs normally produce 18 replay rows.
- Comparisons use actual complete strings or actual rejection reasons in memory,
  not only hashes or timings. Rejection consistency says only that the same
  filter reason recurred; discarded decoder histories are not compared.
- `audit_summary.inputs` lists distinct terminal counts for each configuration,
  within-configuration stability, configuration agreement and capture agreement.
- Global `translation_ms` is capture plus replay translation wall intervals.
  `wall_ms` covers setup, capture and replay. `work_profile` aggregates all phases;
  its current-thread CPU counters exclude ORT worker threads and the monitor.
  Global HWM and memory-probe statistics also span the entire audit.
  Top-level MT thread counts describe capture; each replay row records its own
  count. `initialization_ms` describes the initial MT setup. `fresh_process`
  applies to the whole audit, not independently to each replay configuration.

| Classification | Meaning |
| --- | --- |
| `WITHIN_CONFIGURATION_VARIATION` | At least one identical input produced different terminal results in the same configuration. |
| `CONFIGURATION_DIFFERENCE` | Repeats were stable within each configuration, but one and two threads differed. |
| `CAPTURE_REPLAY_DIFFERENCE` | Both replay configurations agree, but at least one result differs from the concurrent capture. |
| `CONSISTENT` | Every replay result agrees with capture; this can include consistently rejected or inaccurate translations. |

The classification uses the first matching row in that order. Per-input flags
remain available to show simultaneous differences. `configurations_match` is
true only when each configuration is stable and they agree. No classification
certifies translation meaning. Ordinary diagnostic reports, URLs, credentials,
player telemetry and real caption transcripts are not added or changed.

## Device sequence

After CI succeeds, install the APK update. Stop video and captions, close the
lab and reopen it in a fresh process. Run button 11 once, wait for completion,
then share the whole JSON. Reuse the saved passed test 8; run 8 first only if
the lab reports `run-controls-first`. There is no need to rerun test 10 first.
Keep button 6 disabled. Modes 8–11 cannot substitute for legacy controls 3/5
in the live gate, even with fabricated passing RTF or a consistent audit.

JVM checks cover exact source preservation across producer/worker handoff,
missing/duplicate outcomes, capture bounds, repeated-output comparisons,
rejection reasons, complete replay coverage, mode budgets and live-gate
isolation. Targeted Kotlin/UI compilation uses real Android and ORT APIs.
Full Gradle, lint, APK assembly, Robolectric, native Vosk/ORT inference,
Android UI and the on-device audit require their respective CI/device checks.
