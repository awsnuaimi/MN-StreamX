# Phase 23 — One explicit start and a durable resident-trial receipt

## Findings and scope

The supplied v1.1.355.1 report contained serial `DIRECT_*`/Vosk load-close measurements and no resident-trial evidence. The user confirmed that activation succeeded and that he stayed on the same channel without manually restarting captions. This does not establish that the resident route never started: old startup/cancellation/memory events could be overwritten by later serial work.

Two code paths explain why this needed correction:

1. `CaptionViewModel.save()` permits the repository's settings flow to reconcile before `save()` returns. It then explicitly clears `activeKey` and reconciles again. If the Polish runner is already armed from an earlier cancelled session, the early start can consume a one-shot resident activation and the explicit restart can select the serial route. No manual channel change is necessary for this ordering. A test of the actual uploaded ViewModel reproduced an early worker start while save was still pending. The same test passes after the fix.
2. Resident activation is consumed before native loading, but `RESIDENT_ROUTE` is recorded only after initialization. Service starts clear current totals, and the client can recover from memory pressure with another service attempt. Consequently, absence of resident counters in a later serial report does not identify whether the trial was unused, cancelled before audio, or refused by the guard.

The ViewModel now defers reconciliation while an explicit Polish settings change is committing, including renderer rebinding. It arms/restarts once on commit. Both publication-before-return and publication-after-return are tested. Existing style-only edits, explicit retries and restored settings retain their behavior.

## Durable receipt

`ResidentLiveAttempt` writes one bounded atomic record in the application's private no-backup directory. It contains fixed categories, numeric counters, booleans and start time. It contains no dialogue, exception messages, channel details, stream URLs, credentials or device identifiers.

The record begins before control validation and activation consumption. It records consumption, model-loading stage, first actual PCM processing, bounded work/queue/age counters, sampled memory peaks and explicit guard refusal. Periodic counter writes are throttled to four seconds; initialization milestones and terminal outcomes flush immediately. Diagnostics write errors do not stop translation.

A normal diagnostics export reads this record on its IO dispatcher. It survives current-counter resets, subsequent serial sessions and process restarts. The section is clearly marked as a **last saved attempt**, possibly from an earlier process. A saved STARTING/AUDIO phase is not proof that the process is still alive and is not sufficient to diagnose a native crash. CANCELLED denotes coroutine cancellation; it does not prove that the user changed a channel or stopped captions. Rebinding and service memory callbacks can also cancel work. MEMORY with a saved guard refusal specifically identifies a refusal captured by this trial's cooperative guard.

| Field | Meaning |
| --- | --- |
| `RESIDENT_ARMED pending=true` | An activation flag is still unused; not a claim about a running process |
| `phase=STARTING` | Trial entered initialization; final outcome may not have been saved |
| `consumed=true,pcm=false` | Activation was consumed, but actual PCM processing had not begun at the last saved transition |
| `phase=AUDIO` | PCM processing had begun at the last saved transition |
| `phase=CANCELLED` | Structured work was cancelled; the record does not infer the cancellation's external cause |
| `phase=STOPPED,reason=MEMORY` | A caught memory failure ended the trial; inspect `guard` for the fixed refusal category |
| `reason=LAG/QUEUE/SPEECH_DEADLINE/TEXT_DEADLINE` | A specific cooperative timing/queue veto ended the trial |
| `phase=FINISHED` | Input/work ended normally, not a quality or long-term stability score |

## Coexistence with live-TV S1 work

The saved S1 package also modifies `domain/diagnostics/DiagnosticReport.kt`. Phase 23 deliberately leaves that file **byte-for-byte unchanged from the supplied source archive**. `ResidentTrialReport` decorates the existing export rather than replacing it, retaining the core live-TV report, including S1 telemetry when installed. Neither playback/reconnection files nor the S1 watchdog are part of this patch. The exported text retains its 64 KiB cap; if additional space is needed, the wrapper first reduces optional oldest saved interruption rows. In a report whose core data already fills the cap, the core report takes priority.

## First TV check after Build APK succeeds

1. Install the build containing all Phase 23 files. Keep the existing downloaded/prepared models and successful controls.
2. Stop captions, enable option **6. Einmaligen kontinuierlichen Live-Test aktivieren**, close the lab, and start Polish → Arabic captions on the same channel.
3. Stay on that channel for roughly **one minute**. This is a startup/route-verification check, not a sustained performance test. If a stop message appears, export immediately instead of waiting.
4. Export the normal application report and include **آخر محاولة محفوظة للمسار المقيم / Last saved resident caption attempt**, along with the caption measurements. Do not repeat synthetic controls simply to wait five minutes.
5. A 5–10 minute performance observation is useful after the receipt establishes that PCM and resident translation really ran. Do not infer this from an activation success message alone.

## Validation and remaining work

- Targeted compilation uses project Kotlin 1.9.24, Android SDK 35 signatures, JVM target 17, `-no-jdk` and `-Werror`.
- It includes all modified production sources, the ViewModel and diagnostics repository, plus the prior service/lab sources.
- The unchanged `CaptionWorker` qualifier is copied verbatim for this targeted compile. `BuildConfig.VERSION_NAME` has a generated-signature compile fixture; real Gradle-generated Hilt/kapt sources are outside this check.
- The uploaded original ViewModel fails the new ordering regression test; the patched sources pass the same test and the included existing caption/diagnostics/ViewModel tests. Counts and logs are in `validation/`.
- Full APK assembly, Gradle lint/kapt, Robolectric/Compose UI tests and real TV audio/video execution were not performed here.

This change fixes startup ordering and preserves evidence. It does not increase memory limits, change model weights, solve semantic hallucinations/Arabic grammar, or prove that this ordering alone caused the supplied TV session. Memory callbacks, rebinding, native exits and sustained throughput remain subject to the next device report.