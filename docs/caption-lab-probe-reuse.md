# Caption lab probe reuse — Phase 33

## Evidence

The two-thread combined trials processed the same 18 s synthetic fixture in
16,466 ms and 15,987 ms (RTF 0.9148 and 0.8882), with three accepted translations,
no missing PCM and no queue drops. The latest one-thread run took 17,505 ms but
rejected one translation for repetition and ran 25 cached decoder calls instead
of 34. Its lower workload prevents treating this pair as a controlled speed ratio.
Mechanical acceptance is not a semantic-quality score.

The latest ASR path took 14,524 ms: its native accept scopes totalled 12,895 ms
and its guard scopes 1,587 ms. Scopes are inclusive and workers overlap; these
numbers cannot simply be subtracted from the combined timer. The 0.8 target for
18 s is 14,400 ms. Neither existing two-thread trial meets that target, and
neither tested video or live broadcast input.

RootLabGuard previously held its guard and report locks while collecting PSS,
writing report data and saving checkpoints. Both inference workers could wait
behind a periodic probe. The candidate tests bounded reuse during that wait.

## Separate candidate

Button 10 uses `mode=continuous-budgeted-2t-probe` and
`memory_guard_policy=bounded-memory-snapshot-reuse-v1`. It uses the same prepared
weights, two MT intra-op threads, one inter-op thread, Vosk owner, 18 s fixture,
two-entry utterance queue, greedy/repetition rules and measured timers as test 9.
It requires the existing passed two-thread text comparison (test 8). Its archive
has a different mode filename and cannot substitute for any live-gate report.

Existing modes retain zero snapshot reuse and the ordinary 500 ms PSS interval.
The production resident runner/guard, default pipeline and live gate are unchanged.

## Sampling and synchronization

Only ordinary unprojected, unrecorded, zero-reserve callbacks may reuse a
successful snapshot, for at most 250 ms from the beginning of its physical read.
The age includes lock/report waits and the probe's own duration. A slow read
cannot make earlier RSS/system data look newly sampled. Expired snapshots,
backward clocks and missing snapshots require another physical probe.

Periodic checks always enter the physical probe path. The Activity's requested
100 ms periodic schedule is unchanged; native probes, scheduling and lock waits
can delay actual execution. Recorded checkpoints, projected checks and calls with
a reserve also bypass snapshot reuse. Projected and recorded checks still force
a new PSS read as before. RSS, native HWM, sampled PSS, projected growth reserves,
system RAM and low-memory thresholds retain their existing limits.

In this candidate only, ordinary PSS sampling is requested earlier, with a 350 ms
minimum interval instead of 500 ms. Forced reads can still occur immediately.
This gives the periodic reader an opportunity to complete before the existing
500 ms PSS freshness budget expires. A reusable snapshot is additionally clipped
to that budget, using the timestamp before retrieving the PSS sample. Hot-path
reuse is refused after either the RSS/system or PSS deadline. Earlier sampling
may increase total CPU work, heat or contention; it is not guaranteed to be faster.

The fast path reads an immutable volatile snapshot without taking the physical
probe lock. Physical probes remain serialized. Stop/cancellation signals are
checked even on the fast path; the candidate's deadline is also checked there.
Refusals are published atomically before report/file work. A failed physical probe
invalidates the reusable snapshot. Finish waits for the physical probe lock;
native owners and worker joining are unchanged.

This changes freshness for ordinary callbacks: pressure arising after a snapshot
may be noticed later than with a new read on every callback. The periodic monitor
remains active, RSS HWM still records native peaks, and recorded-checkpoint and
admission reads are not deferred. These are cooperative application checks, not OS-enforced memory
caps or a guarantee against termination during a native allocation. The policy
is restricted to the explicit lab candidate pending device evidence.

## Reporting

`memory_guard_sampling` contains bounded numeric aggregates:

- `snapshot_reuse_limit_ms`: 250; `pss_reuse_age_limit_ms`: 500.
- `periodic_interval_ms`: the requested schedule, 100, not an observed maximum gap.
- `requests`, `physical_probes`, `coalesced_checks`, `probe_failures`.
- `physical_probe_total_ms`: full guard work, including report/file work and
  report-lock waits; not PSS-only cost. It excludes waiting for the probe lock.
- `max_reused_snapshot_age_ms`: oldest reused RSS/system snapshot from read start.

Terminal aggregates are written after inference workers join and the periodic
monitor is stopped. Intermediate snapshots may not include the current probe's
complete time. Early rejected/cancelled requests need not increment either the
physical-probe or reuse count. A forced process kill can lose the final counters.
No per-event transcript, URL or model path is added by these aggregates.

Raw `combined_wall_ms` and RTF still include the candidate's actual inference,
checks, waits and text-worker drain. No probe cost is subtracted. Current-thread
CPU counters exclude ORT's other native threads and the periodic monitor.

## Device sequence and validation

After the full CI build succeeds, install the APK as an update. Stop video and
captions. Open a fresh lab process and run test 10, then share its complete JSON
including `memory_guard_sampling` and `work_profile`. Existing model preparation
and test-8 control can be reused. Keep button 6 off; this is not live activation.

JVM tests exercise bounded expiry, PSS expiry clipping, slow/failed reads, clock
rollback, stop propagation, nonblocking reuse while a probe is blocked, forced
read serialization, mode/control selection and unchanged memory limits. Existing
telemetry/report size and privacy checks also run. Targeted compilation uses
actual Android SDK 35 and ORT Android 1.23.2 signatures, Kotlin 1.9.24, JVM target
17 and Kotlin warnings as errors. BuildConfig's compile-time constant is generated
locally as Gradle normally does; no production API implementation is stubbed.
The host runs JDK 21, whereas CI uses JDK 17. Full Gradle, lint, APK assembly,
Robolectric, native model inference, Android UI and on-device performance have
not been run locally for this patch. Unit scheduling tests establish behavior,
not a TV speed gain. No thresholds, trained values or translation filters change.