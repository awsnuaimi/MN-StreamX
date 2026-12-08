# Caption PSS sampling overhead

Base: successful build 375, commit `04d9dd01cdbf5d7ed7d0e04904ad552c9d1302fa`.

## Observed control

The supplied `continuous-budgeted` control completed its procedure, but did not satisfy
live activation requirements. It processed 18000 ms of synthetic audio in 19832 ms:
`combined_rtf=1.101777...`. The activation threshold remains 0.8, or 14400 ms for this
fixture. It accepted two translations and rejected one for repetition; its translation
outcome was `partial`. A completed lab procedure is distinct from an accepted control.

Memory stayed within the isolated test limits: process RSS high-water mark was
321940 KiB (314.4 MiB) against 448 MiB; peak sampled PSS was 289235 KiB (282.5 MiB)
against 352 MiB. The test did not include playback or real live audio. These memory
results therefore do not establish headroom during live television playback.

The report recorded 178 PSS probes taking a cumulative 15449 ms, about 86.8 ms per
probe. That aggregate includes multiple phases of the experiment, including work
outside the combined timed interval. It must not be subtracted from 19832 ms or used
to claim a corrected RTF. Likewise, speech and translation intervals overlap and their
durations must not simply be added to estimate end-to-end delay.

## Change

RootPssSampler now supports a bounded configurable interval. Its original 100 ms
default remains available. The lab and resident live guards explicitly select 500 ms
for routine PSS sampling. Explicit lab checkpoints and projected admissions continue
to force fresh PSS readings exactly as before. Sample age is measured from the end of
the read; probe duration, total count and peak sampled value remain actual measurements.

RSS, RSS high-water mark, available RAM and Android memory-pressure checks keep their
previous cadence. RSS/PSS limits, allocation reserves, repetition rejection, translation
requirements and the real measured RTF activation threshold are unchanged.

This changes PSS temporal resolution: a routine PSS peak shorter than the interval can
be missed between samples. PSS was already sampled rather than an instantaneous native
high-water mark. Fresh phase/admission checkpoints and RSS/system checks remain in
place. The patch trades fewer expensive routine reads for coarser routine PSS sampling;
it does not disable a memory guard or increase a memory limit.

Budgeted reports add `pss_min_interval_ms` and `pss_forced_probe_count`. The minimum
routine interval is not a guarantee of evenly spaced samples; forced checkpoints can
produce additional readings.

## Validation and next test

Tests cover expensive reads, caching, forced checkpoints, backward clocks, invalid
readings, preserved PSS-limit rejection, bounded intervals and an identical simulated
polling schedule at both intervals. Fake-clock probe-cost tests establish sampler
behavior, not a predicted speed-up on the television. Both Android guards are compiled
against Android SDK signatures. Production and JVM tests compile in separate modules
with Kotlin 1.9.24, JVM target 17 and warnings as errors.

After applying the files and building, close playback and captions, then repeat only
lab test 5 in a fresh lab process. Compare the raw JSON: probe count/cost, combined RTF,
memory peaks and translation rejections. Do not normalize the measured RTF by removing
diagnostic time. The test may still fail speed, translation or memory requirements.
Do not bypass the repetition filter or force button 6 to accept a partial control.

No native inference, full APK/Gradle/lint build or television performance test was run
in the local validation environment. A device A/B measurement is required before
claiming a real-time throughput improvement.