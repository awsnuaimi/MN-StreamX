# Phase 25 — Identify the resident caption cancellation caller

## Evidence and scope

The v1.1.362.1 report records `CANCELLED / TEXT_LOAD`, `elapsed_ms=4631`, activation consumed,
`pcm=false`, zero audio and zero translation attempts, and `guard=NONE`. It establishes early
cancellation, not its caller. The elapsed time is when cancellation was observed/saved after
synchronous work, not necessarily when it was requested. No memory guard veto is recorded;
this does not rule out an Android memory callback, lifecycle event or process termination.

The saved resident start is 2026-12-05T15:06:49.705Z. Subsequent serial `DIRECT_*` measurements
cannot benchmark the resident path. Opening diagnostics can itself dispose the player binding;
interpret cancellation together with the audio/attempt counters and the test observation.

Baseline: public repository `awsnuaimi/MN-StreamX`, Build APK run 362, attempt 1,
commit `eaa2634543112483c26ef53c3c5cb6642ccc4419`. Phase 24 is present in that exact source.
This update makes the next device cancellation attributable. It does not claim that the TV's
unknown cancellation trigger, translation accuracy or live throughput has been fixed.

## Implementation

- `CaptionStopOrigin` is a fixed enum with stable integer IPC codes. `CaptionStopped` carries
  a code through coroutine cancellation. No provider exception messages, channel/media keys,
  dialogue, URLs or device identifiers are written to the receipt.
- Binding readiness checks, disposal, ViewModel changes and service shutdown/memory callbacks
  attach their known call-site category. Unknown parent cancellation remains UNKNOWN or
  CLIENT_CANCELLED rather than inventing a cause. The category names identify call sites,
  not proof of the underlying system fault or a manual user action.
- The pipeline job is cancelled before native cancellation and before closing the service's
  PCM channel. This prevents a generic channel cancellation from masking the typed request.
- The client sends the stop category and waits asynchronously for a matching session's STOP_ACK
  before unbinding, for at most 500 ms. A failed send or terminal DONE skips the wait. The wait
  occurs only in NonCancellable teardown; it does not block the main thread or delay inference.
  The acknowledgement confirms delivery of the cancellation request, not completion of native
  resource cleanup. A stuck/dead peer still has a bounded fallback.
- Receipt schema 2 persists the application version code and stop origin. Strict schema 1
  receipts remain readable with build 0 and UNKNOWN. Writes remain atomic and metric updates
  remain throttled. The model revision string is a model/control compatibility marker, not
  the APK's Git revision; VERSION_CODE now disambiguates the installed build.
- The ordinary report adds `RESIDENT_LAST_BUILD` and `RESIDENT_LAST_CANCEL`. The shared
  `DiagnosticReport.kt` and live stability S3 implementations are preserved.

## Interpreting the new origin

| Origin | Recorded call site |
| --- | --- |
| PLAYER_PAUSED / PLAYER_IDLE / PLAYER_ENDED / PLAYER_NOT_READY | Player readiness no longer permits the existing caption binding. |
| PLAYER_MISSING / AUDIO_MISSING / MEDIA_MISSING / MEDIA_MISMATCH | Required player/audio/media binding no longer matches. |
| LIFECYCLE_STOPPED | The binding observes a lifecycle below STARTED. |
| BINDING_DISPOSED / HOME_HOST_DISPOSED | The corresponding Compose effect was disposed. |
| INPUT_REBOUND / SETTINGS_CHANGE / EXPLICIT_START / USER_RETRY | A local input/settings/start request replaced the active pipeline. |
| TRIM_MEMORY / LOW_MEMORY_CALLBACK | A service memory callback actually stopped the pipeline; guard=NONE alone did not exclude it. |
| SERVICE_REPLACED / SERVICE_UNBOUND / SERVICE_DESTROYED | The service received the corresponding replacement/teardown event. |
| BINDER_DIED / REPLY_FAILED / IPC_* | A binder or response path terminated the request. |
| UNKNOWN / CLIENT_CANCELLED | A cancellation was observed without a more specific typed cause; do not infer a user action. |

## Validation and limits

- Targeted Kotlin 1.9.24 / Compose compiler 1.5.14 compilation: 209 actual source and JVM-test
  files, Android SDK 35 signatures, JVM target 17, -Werror. Includes the real client, service,
  wire, runner, persistence, ViewModel and player caption binding.
- 355 plain JVM tests passed. New checks cover structured cancellation across worker contexts,
  distinct ViewModel replacement/stop causes, schema 1 compatibility, durable schema 2 origin
  and build, rejection of arbitrary text, and bounded teardown acknowledgement timing.
- A Robolectric regression in PolishCaptionClientTest checks actual Messenger stop payload,
  wrong-session acknowledgements and unbind ordering. It is included for normal GitHub CI;
  it was not run or counted among the 355 local tests.
- Full HomeCaptionHost/UI compilation, Android/Robolectric tests, Hilt/kapt, lint and APK/native
  builds were not executed here. The ordinary GitHub verification and release build remain required.
- No device inference or live playback ran here. No memory caps, model weights, admission rules,
  opt-in policy, speaker detection or translation algorithms changed.

## Device check after a successful build

1. Stop generated captions, activate lab option **6. Einmaligen kontinuierlichen Live-Test aktivieren**,
   close the lab, and start Polish to Arabic captions on one channel with dialogue.
2. Stay on that channel for about one minute. Export immediately after a stop message. If captions
   work, note that before opening diagnostics, since navigation may legitimately end the binding.
3. Send the normal report, especially RESIDENT_LAST_BUILD, RESIDENT_LAST_CANCEL and the resident
   audio/attempt counters. A report retaining build 0 belongs to an older schema-1 receipt and
   cannot identify the new build's cancellation source.
4. A 5–10 minute endurance test becomes useful after PCM and translation attempts actually run.
   Waiting longer cannot turn an already cancelled startup attempt into a resident session.