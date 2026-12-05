# Phase 26 — Start resident captions after player readiness

## Device evidence

The v1.1.364.1 receipt is from version code 136401 and records STOPPED / WAIT_AUDIO /
SPEECH_DEADLINE after 20883 ms, with consumed=true, pcm=false, audio_ms=0 and attempts=0.
The guard recorded NONE. This is input inactivity before any recognised PCM, not evidence
that ASR spent twelve seconds processing audio. UNKNOWN is the cancellation-origin field's
default for a non-cancellation stop; it does not turn this STOPPED result into CANCELLED.

The scheduler explicitly threw SPEECH / 12000 / 12000 when its input receive timed out.
The ASR compute limit is 8000 ms. The same report includes a playback selection with a
32134 ms first frame and a startup connection timeout. Its timeline is consistent with
caption startup outrunning player readiness, but the report does not trace every callback
or independently prove the renderer's PCM state at the instant of the trial.

Baseline: awsnuaimi/MN-StreamX, successful Build APK 364, attempt 1,
commit 0ee1f72e1c1784a68aedf576dd398dda8c4a1590.

## Correctness changes

1. CaptionPlaybackGate admits a new media binding only after STATE_READY. Initial
   STATE_BUFFERING keeps the input unbound, so explicit activation remains pending instead
   of consuming a resident trial and loading native models during a cold network wait.
2. After READY, BUFFERING for the same media keeps the existing binding. Pause, idle,
   ended, lifecycle stop, invalid media and a new media attempt reset readiness. The gate
   is remembered per player, audio tap, channel and lifecycle owner.
3. Missing audio has its own CaptionAudioWaitException and durable AUDIO_WAIT reason.
   The pipeline reports the existing, translated AUDIO_ENDED message rather than SLOW_DEVICE.
   RESIDENT_AUDIO_WAIT carries only a numeric wait duration across the strict IPC whitelist.
   The twelve-second input wait and eight-second ASR compute budget are unchanged.
4. Continuous audio now has an explicit openContinuous feed contract. A boolean in the
   existing READY response selects that feed across the service boundary. The receiver
   owns its policy; closing/replacing a feed cannot leave a global quiet-PCM flag behind.
5. Continuous feeds retain quiet PCM. The old assembler replaced quiet windows with empty
   arrays, which the continuous scheduler rejects and which cannot advance a recogniser's
   acoustic clock or provide its pause samples. Retaining those samples preserves duration
   and endpointing input. It does not identify speakers or certify transcription accuracy.
   Existing batch feeds retain their old energy gate and empty silence markers. Queue and
   sample capacities are unchanged; quiet continuous windows use the same bounded storage
   as non-quiet windows.

STATE_READY is a player readiness signal, not proof of actual PCM delivery. If a valid
READY player still produces no captured audio, the bounded AUDIO_WAIT stop remains. The
new device receipt can distinguish that from recognition compute time and later input gaps.

## Validation

- 371 plain JVM tests passed after a 212-source targeted compilation with Kotlin 1.9.24,
  Compose compiler 1.5.14, Android SDK 35 signatures, JVM target 17 and -Werror.
- Tests cover forty seconds of initial buffering with the real CaptionViewModel and no
  worker start, exactly one start on READY, retention through rebuffering, media/owner
  replacement, typed input timeout, unchanged ASR compute budget, durable AUDIO_WAIT,
  numeric IPC filtering, and quiet PCM duration/ordering without changing playback buffers.
- Replacing only the new gate's decision with the predicate extracted from the exact v364
  PlayerCaptionBinding produces six expected failures in the same 371-test suite. This
  comparison exercises the original predicate through the pure adapter and ViewModel; it
  is not an Android Compose/ExoPlayer device test or a full unmodified-APK test.
- Two additional Robolectric tests exercise actual client Messenger READY selection with
  the real CaptionAudioTap, continuous quiet samples, and batch/legacy compatibility.
  They are included for GitHub CI, not executed or counted among the 371 local tests.
- The real client, service, wire, scheduler, runner, tap, assembler and Compose binding
  were compiled in the targeted subset. Full APK/native build, Hilt/kapt, lint, Robolectric
  and Android UI tests were not run here. No live TV/native inference ran here.
- Shared DiagnosticReport, S4 playback/recovery/load-control, memory limits/guards and
  native weight/paging code remain unchanged. No translation weights or grammar rules changed.

## First device check

1. Install the successful build, stop generated captions and activate lab option
   6. Einmaligen kontinuierlichen Live-Test aktivieren. Close the lab and start Polish
   to Arabic captions on one channel with dialogue.
2. Let the channel become ready. Initial loading should not consume the resident attempt.
   Model loading begins once readiness permits binding; a cold model load still takes time.
3. If captions work for one minute, continue for 5–10 minutes. On a stop message, export
   normal diagnostics immediately. Note whether captions worked before navigating away.
4. Send the resident build, phase, stage, reason, pcm/audio/attempt counters and caption
   measurements. We need AUDIO and real attempts. A later WAIT_AUDIO / AUDIO_WAIT result
   with pcm=false still indicates a capture/delivery problem requiring those new observations.