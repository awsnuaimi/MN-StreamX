# Phase 24 — Preserve caption initialization through renderer startup

## Evidence from the TV

The supplied v1.1.359.1 receipt records `CANCELLED / VERIFY`, activation consumed, `pcm=false`, zero audio and zero translation attempts, with `elapsed_ms=3770` and `guard=NONE`. It establishes that the trial was cancelled before it processed audio. The elapsed value is when cancellation was observed/saved after synchronous verification, not necessarily the instant cancellation was requested. The memory values are sampled worker values, not total application memory or proof that no system memory callback occurred.

The subsequent `DIRECT_*` measurements describe serial processing. They cannot be used to benchmark resident live translation. The longest live playback selection in that report had no confirmed output stall, retry or player error; there is no evidence here requiring a live-buffer change.

## Reproduced startup paths

1. `CaptionAudioTap.sourceLanguage()` used to advance the PCM epoch when track metadata arrived. Fixed Polish recognition does not need a new PCM timeline merely because `null` becomes `pl`.
2. Initial audio-sink `flush/reset/discontinuity` advanced the epoch even when there was no active feed or no full audio window had reached inference. `PlayerCaptionBinding` treated those epoch changes as a new media binding and its effect cleanup bound `null`, cancelling initialization.
3. Enabling caption audio rebuilds the player with the capturing renderer. The old surface could publish the tap together with the previously running, non-capturing player before `configureCaptionAudio()` completed. Replacing that player then invalidated the early caption binding.

The exact uploaded tap/binding were compiled and tested against the new regressions. Three checks failed. The ViewModel regression produced three inference starts while the same player/media remained selected. The patched sources pass these checks. This reproduces a code path consistent with the receipt; the old receipt does not identify which particular callback requested cancellation on the TV.

## Changes

- Track language now has a separate `languageEpoch`. The existing PCM `epoch` describes a discontinuity after a complete audio window was handed to a feed.
- An initial flush with no delivered window resets partial assembly/queued state without creating a new caption binding. After a delivered window, a real discontinuity still clears old audio and invalidates inference. Repeated flushes of an already cleared timeline do not create repeated restarts.
- Feed replacement, close, PCM acceptance, metadata updates and discontinuity mutation are serialized briefly. No native inference, disk access or blocking wait occurs inside the tap lock. Closing an old feed still cannot detach a newer one.
- The binding observes language revisions only for automatic source selection outside the explicit Polish backend. Explicit/fixed language routes retain their initialization when metadata arrives. Real PCM epoch changes update the key directly without first unregistering/re-registering listeners and temporarily binding null.
- `rememberInstalledCaptionAudio()` publishes the requested tap only after its renderer configuration finishes for the session owner. `PlayerSurface` reports the capturing player/tap pair after this barrier. This is completion ordering, not a timed delay.
- Model weights, memory limits, one-shot activation rules, resident scheduling and diagnostic receipts remain unchanged.

The uploaded S3 playback/reconnection/load-control implementations and the shared diagnostic exporter are not replaced by this patch. The only surface change is when the existing caption-binding callback receives a player/tap pair. Renderer reconfiguration still occurs once per actual capture-mode change through the existing session method.

## Validation

- Kotlin 1.9.24, Android SDK 35 signatures, JVM target 17, Compose compiler 1.5.14, Compose runtime API 1.7.3, `-no-jdk`, `-Werror`.
- Targeted compilation includes the tap, actual `PlayerCaptionBinding`, `EmbeddedCaptions`, new Compose installation helper, caption/ViewModel/diagnostic sources and current S3 domain signatures.
- 341 plain JVM tests passed, including startup metadata/flush regressions, real discontinuity invalidation, existing feed behavior and earlier caption tests.
- Four additional checks run the actual installation helper with the common Compose runtime on the JVM: initial install, disable, re-enable and changed owner. They use runtime-desktop 1.7.3 with the Android-API-compiled helper. These are not Android lifecycle, real ExoPlayer or device tests.
- The full `PlayerSurface` file and complete Android application were not compiled as part of this targeted source subset. The surface change is supplied as its complete current file and requires normal GitHub Gradle/kapt/lint/build validation. No APK, Robolectric/Compose UI suite or live TV/native inference ran here.

## First device check

1. Install the successful build containing these files. Existing models and successful controls can remain.
2. Stop generated captions, activate lab option **6. Einmaligen kontinuierlichen Live-Test aktivieren**, close the lab, and start Polish → Arabic captions on the same channel.
3. Stay on that channel for approximately one minute without restarting captions. Export immediately if a stop message appears.
4. Send normal diagnostics, especially **آخر محاولة محفوظة للمسار المقيم**, and state whether any generated captions appeared before opening diagnostics.
5. We need evidence that PCM and resident attempts progressed beyond VERIFY. If they did, sustained 5–10 minute performance testing becomes useful. An activation success message alone is insufficient.

This fixes premature startup cancellation. It does not certify translation accuracy, Arabic grammar, speaker separation or sustained real-time throughput. The next TV receipt can still reveal a distinct memory, timing, native or lifecycle problem.