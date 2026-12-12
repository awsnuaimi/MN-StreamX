package mnstudio.apps.mnstreamx.ui.component.player

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.hls.HlsManifest
import mnstudio.apps.mnstreamx.domain.performance.HlsWindowSample
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.ExoPlaybackException
import mnstudio.apps.mnstreamx.domain.model.Channel
import mnstudio.apps.mnstreamx.domain.model.LiveRecoveryPhase
import mnstudio.apps.mnstreamx.domain.model.LiveRecoveryState
import mnstudio.apps.mnstreamx.player.PlaybackDiagnostics
import mnstudio.apps.mnstreamx.player.controller.LiveBufferAttempt
import mnstudio.apps.mnstreamx.player.controller.PlayerController
import mnstudio.apps.mnstreamx.player.recovery.LiveRecoveryController
import mnstudio.apps.mnstreamx.player.recovery.LiveRecoveryErrors
import mnstudio.apps.mnstreamx.player.recovery.LiveRuntimeRetryBudget
import mnstudio.apps.mnstreamx.player.recovery.PlaybackConnection
import mnstudio.apps.mnstreamx.util.LoadTimings
import mnstudio.apps.mnstreamx.domain.performance.PerformanceOutcome
import mnstudio.apps.mnstreamx.domain.performance.LivePlaybackError
import mnstudio.apps.mnstreamx.domain.performance.LivePlaybackErrorOrigin
import mnstudio.apps.mnstreamx.domain.performance.LivePlaybackHealthJournal
import mnstudio.apps.mnstreamx.domain.performance.LivePlaybackHealthSession
import mnstudio.apps.mnstreamx.domain.performance.StabilityConnection
import mnstudio.apps.mnstreamx.domain.performance.StabilityIdentity
import mnstudio.apps.mnstreamx.domain.performance.AdaptiveBufferDecision
import mnstudio.apps.mnstreamx.domain.performance.LiveBufferProfile
import mnstudio.apps.mnstreamx.domain.performance.LiveStreamFormatHint
import mnstudio.apps.mnstreamx.domain.performance.LiveReadStallPolicy
import mnstudio.apps.mnstreamx.domain.performance.LiveFormatCapabilities
import mnstudio.apps.mnstreamx.domain.performance.LiveBufferIntegrityGuard
import mnstudio.apps.mnstreamx.domain.performance.LiveBufferStarvationGuard
import mnstudio.apps.mnstreamx.domain.performance.LiveFormatReliability
import mnstudio.apps.mnstreamx.domain.performance.LiveFormatAudit
import mnstudio.apps.mnstreamx.domain.performance.LiveFormatBlock
import mnstudio.apps.mnstreamx.domain.performance.LiveWatchdogBlocker
import mnstudio.apps.mnstreamx.domain.performance.LiveFormatPolicy
import mnstudio.apps.mnstreamx.domain.performance.LiveFormatReason
import mnstudio.apps.mnstreamx.domain.performance.XtreamLiveCapabilities
import mnstudio.apps.mnstreamx.domain.performance.XtreamLiveRoute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import mnstudio.apps.mnstreamx.data.source.xtream.XtreamCapabilityProbe
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.io.EOFException

@androidx.annotation.OptIn(UnstableApi::class)
internal class PlayerPlaybackSession(
    private val controller: PlayerController,
    initialChannel: Channel,
    private val scope: CoroutineScope,
    private val network: Flow<PlaybackConnection>,
    private val onError: (Channel, String?) -> Unit,
    private val onBuffering: (Channel, Boolean) -> Unit,
    private val isSelected: (Channel) -> Boolean,
    private val onStarted: (Channel, String) -> Unit = { _, _ -> },
    private val onRecovery: (Channel, LiveRecoveryState) -> Unit = { _, _ -> }
) {
    var player by mutableStateOf<ExoPlayer?>(null)
        private set
    private var channel = initialChannel
    private var playbackPreferences = controller.stabilityPreferences()
    private var bufferSelection = Any()
    private var formatRoute = XtreamLiveRoute.parse(initialChannel.streamUrl, initialChannel.id)
    private var formatRun: LiveFormatPolicy? = null
    private var lastAttemptFormat: LiveStreamFormatHint? = null
    private var auditLastStarted: LiveStreamFormatHint? = null
    private val formatAudit = LiveFormatAudit(System::currentTimeMillis, controller.formatMemory::record)

    private fun resetFormatForNetwork() {
        formatRun?.let { format ->
            val before = format.snapshot()
            format.networkChanged()
            formatAudit.blocked(before, format.snapshot(), LiveFormatBlock.NETWORK)
        }
        publishFormat()
    }

    private fun resetFormatForPermission() {
        formatRun?.let { format ->
            val before = format.snapshot()
            format.permissionLost()
            formatAudit.blocked(before, format.snapshot(), LiveFormatBlock.NON_ELIGIBLE)
        }
        publishFormat()
    }
    private fun capabilities() = formatRoute?.let(XtreamLiveCapabilities.registry::lookup)
        ?: LiveFormatCapabilities.UNKNOWN
    private fun publishFormat() { formatRun?.let { health?.formatSelection(it.snapshot()) } }

    private var retryToken = 0
    private val runtimeRetryBudget = LiveRuntimeRetryBudget()
    private var generation = 0L
    private var started = false
    private var listener: Player.Listener? = null
    private var permissionListener: Player.Listener? = null
    private var networkJob: Job? = null
    private var capabilityJob: Job? = null

    private fun refreshCapabilitiesAfterOutput() {
        val route = formatRoute ?: return
        if (stabilityConnection != StabilityConnection.VALIDATED || capabilityJob?.isActive == true ||
            !XtreamLiveCapabilities.registry.probeDue(route)) return
        capabilityJob = scope.launch(Dispatchers.IO) { XtreamCapabilityProbe.shared.refresh(route) }
    }

    private fun cancelCapabilityCheck() { capabilityJob?.cancel(); capabilityJob = null }
    private var progressJob: Job? = null
    private var savedPosition = 0L
    private var wasLive = true
    private var shouldPlay = true
    private var health: LivePlaybackHealthSession? = null
    private var bufferDecision: AdaptiveBufferDecision? = null
    private var stabilityConnection = StabilityConnection.UNKNOWN
    private var stabilityNetworkHandle: Long? = null
    private val recovery = LiveRecoveryController(
        scope = scope,
        onState = { state ->
            health?.recoveryChanged(state.phase)
            if (state.phase == LiveRecoveryPhase.WAITING_NETWORK) {
                resetFormatForNetwork()
                health?.bufferEnded()
                retireAttempt()
                onBuffering(channel, false)
            }
            onRecovery(channel, state)
        },
        retry = ::retrySelection,
        onTimeout = {
            failed(
                PlaybackException("Live playback stalled", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT),
                LivePlaybackErrorOrigin.WATCHDOG
            )
        },
        canRetry = { started && isSelected(channel) && player?.canPlayLive() == true },
        nowMs = SystemClock::elapsedRealtime,
        onPolicyEvent = { event -> health?.recoveryPolicy(event) },
        autoReconnect = { playbackPreferences.reconnect }
    )

    private var captionAudio: mnstudio.apps.mnstreamx.player.caption.CaptionAudioTap? = null
    fun configureCaptionAudio(tap: mnstudio.apps.mnstreamx.player.caption.CaptionAudioTap?) {
        if (captionAudio === tap) return
        val running = started
        val previousTracks = player?.trackSelectionParameters
        val previousVolume = player?.volume
        val previousSpeed = player?.playbackParameters
        if (running) stop()
        captionAudio = tap
        formatRun = null; lastAttemptFormat = null; auditLastStarted = null; bufferSelection = Any()
        controller.configureCaptionAudio(tap)
        if (running) {
            start()
            player?.let { current ->
                previousTracks?.let { current.trackSelectionParameters = it }
                previousVolume?.let { current.volume = it }
                previousSpeed?.let { current.playbackParameters = it }
            }
        }
    }

    fun selectChannel(selected: Channel, retry: Int) {
        if (selected.id == channel.id && selected.streamUrl == channel.streamUrl && retry == retryToken) return
        formatAudit.cancel()
        resetFormatForPermission()
        recovery.reset()
        health?.finish(); health = null
        channel = selected; retryToken = retry
        runtimeRetryBudget.reset()
        playbackPreferences = controller.stabilityPreferences()
        val nextRoute = XtreamLiveRoute.parse(selected.streamUrl, selected.id)
        if (formatRoute?.accountKey != nextRoute?.accountKey) cancelCapabilityCheck()
        formatRoute = nextRoute
        formatRun = null; lastAttemptFormat = null; auditLastStarted = null
        bufferSelection = Any()
        savedPosition = 0L; wasLive = true; shouldPlay = true
        if (started) playSelection(resume = false)
    }

    fun cancelRecovery() {
        cancelCapabilityCheck()
        formatAudit.cancel()
        resetFormatForPermission()
        health?.playbackSuspended()
        recovery.close()
        stopProgressMonitor()
    }

    private fun retrySelection() = playSelection(resume = false, automatic = true)

    fun start() {
        if (started) return
        started = true
        controller.initialize()
        val current = checkNotNull(controller.player)
        player = current
        permissionListener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (!events.containsAny(Player.EVENT_PLAY_WHEN_READY_CHANGED,
                        Player.EVENT_PLAYBACK_SUPPRESSION_REASON_CHANGED)) return
                if (!started || this@PlayerPlaybackSession.player !== player || !isSelected(channel)) return
                if (!player.canPlayLive()) {
                    resetFormatForPermission()
                    health?.playbackSuspended()
                    recovery.playbackPermissionChanged()
                    onBuffering(channel, false)
                    return
                }
                recovery.playbackPermissionChanged()
                if (listener == null) return
                if (player.playbackState == Player.STATE_ENDED) {
                    streamEnded()
                } else if (!player.isPlaying) {
                    if (player.playbackState == Player.STATE_BUFFERING) {
                        onBuffering(channel, true)
                        health?.buffering(player.totalBufferedDuration)
                    }
                    recovery.awaitingPlayback()
                }
            }
        }.also(current::addListener)
        current.playWhenReady = shouldPlay
        val recovering = recovery.resume()
        networkJob = scope.launch {
            network.collect { value ->
                val handle = (value as? PlaybackConnection.Online)?.networkHandle
                if (stabilityNetworkHandle != null && handle != stabilityNetworkHandle) {
                    health?.stabilityConnectionChanged(StabilityConnection.UNKNOWN)
                }
                val previousConnection = stabilityConnection
                val previousHandle = stabilityNetworkHandle
                stabilityNetworkHandle = handle
                stabilityConnection = when (value) {
                    PlaybackConnection.Unknown -> StabilityConnection.UNKNOWN
                    PlaybackConnection.Offline -> StabilityConnection.OFFLINE
                    is PlaybackConnection.Online -> if (value.validated) StabilityConnection.VALIDATED else StabilityConnection.UNVALIDATED
                }
                if (previousConnection != stabilityConnection || previousHandle != handle) {
                    cancelCapabilityCheck()
                    resetFormatForNetwork()
                }
                health?.stabilityConnectionChanged(stabilityConnection)
                recovery.networkChanged(value)
            }
        }
        if (!recovering) playSelection(resume = true)
    }

    private fun playSelection(resume: Boolean, automatic: Boolean = false) {
        val created = player ?: return
        if (!isSelected(channel)) return
        val route = formatRoute
        val originalFormat = LiveStreamFormatHint.from(channel.streamUrl)
        val allowedFormats = capabilities()
        val memoryKey = route?.memoryKey(captionAudio != null)
        val manualFormat = playbackPreferences.format.preferredFormat()
        val format = formatRun ?: LiveFormatPolicy(originalFormat, allowedFormats,
            if (manualFormat == null) memoryKey?.let(controller.formatMemory::lookup) else null,
            manual = manualFormat, fallbackEnabled = playbackPreferences.canFallback).also { formatRun = it }
        val beforeFormat = format.snapshot()
        val streamFormat = format.prepare(allowedFormats, automatic,
            stabilityConnection == StabilityConnection.VALIDATED && created.canPlayLive()) {
            route != null && controller.formatMemory.claimSwitch(route.channelKey, SystemClock.elapsedRealtime())
        }
        val afterFormat = format.snapshot()
        formatAudit.blocked(beforeFormat, afterFormat)
        val auditFrom = auditLastStarted ?: originalFormat
        val actualUrl = if (streamFormat == originalFormat) channel.streamUrl
            else checkNotNull(route?.url(streamFormat))
        val identity = StabilityIdentity.from(actualUrl, channel.id, captionAudio != null)
        if (health == null || bufferDecision == null || lastAttemptFormat != streamFormat) {
            bufferDecision = controller.bufferDecision(identity, playbackPreferences.buffer.manualProfile())
            bufferSelection = Any()
        }
        lastAttemptFormat = streamFormat
        val decision = checkNotNull(bufferDecision)
        val measurement = health ?: LivePlaybackHealthJournal.begin(identity, controller.stabilityMemory,
            captionAudio != null, decision).also {
            health = it
            it.stabilityConnectionChanged(stabilityConnection)
        }
        measurement.stabilityPreferences(playbackPreferences)
        measurement.formatSelection(format.snapshot(), decision)
        controller.checkBufferMemory(decision)
        if (automatic) measurement.retry()
        listener?.let(created::removeListener)
        listener = null
        stopProgressMonitor()
        val selected = channel
        val request = ++generation
        val playWhenReady = !resume || shouldPlay
        if (!automatic) onError(selected, null)
        created.playWhenReady = playWhenReady
        // Automatic attempts are timed by recovery, including its fallback while marked offline.
        if (!automatic && playWhenReady && recovery.waitIfOffline()) {
            created.stop()
            return
        }
        val mediaId = "${selected.id}:$request"
        var bufferAttempt: LiveBufferAttempt? = null
        val hls = measurement.newHlsAttempt()
        val integrity = LiveBufferIntegrityGuard()
        val starvation = LiveBufferStarvationGuard()
        var startupSeekPending = false
        measurement.setStreamFormat(streamFormat)
        var firstFrameRecorded = false
        var firstProgressReported = false
        var startedNotified = false
        var attemptTransfer: mnstudio.apps.mnstreamx.domain.performance.LiveTransferMeter? = null
        fun ownsAttempt() = started && generation == request && player === created && isSelected(selected)
        fun isCurrent() = ownsAttempt() && created.currentMediaItem?.mediaId == mediaId
        fun notifyStarted() {
            if (!startedNotified && isCurrent()) {
                startedNotified = true
                onStarted(selected, mediaId)
            }
        }

        // The selected attempt may still need recovery after Media3 clears its current item.
        fun observePlayback() = scope.launch {
            var previousPosition = created.currentPosition
            var previousVideoCounters: DecoderCounters? = null
            var previousRenderedFrames = 0
            var nextMemoryCheck = SystemClock.elapsedRealtime() + MEMORY_CHECK_MS
            while (true) {
                delay(PROGRESS_SAMPLE_MS)
                if (!ownsAttempt()) break
                val now = SystemClock.elapsedRealtime()
                if (now >= nextMemoryCheck) {
                    nextMemoryCheck = now + MEMORY_CHECK_MS
                    if (decision.profile() != LiveBufferProfile.NORMAL) controller.checkBufferMemory(decision)
                    if (route != null) {
                        val before = format.snapshot()
                        if (format.updateCapabilities(capabilities())) {
                            formatAudit.blocked(before, format.snapshot())
                            publishFormat()
                        }
                    }
                }
                val position = created.currentPosition
                val playbackAllowed = created.canPlayLive()
                val currentItem = created.currentMediaItem?.mediaId == mediaId
                val rawBufferMs = created.totalBufferedDuration
                val buffering = created.playbackState == Player.STATE_BUFFERING
                val loading = created.isLoading
                val load = bufferAttempt?.loadingObservation()
                val transport = if (playbackAllowed && currentItem) {
                    hls.offset(created.currentLiveOffset)
                    hls.windowDistance(created.duration, position)
                    measurement.sampleStream(position, rawBufferMs, created.isPlaying, buffering, loading, load)
                } else {
                    measurement.resetStreamSample()
                    null
                }
                val integritySample = integrity.sample(System.nanoTime() / 1_000_000L, streamFormat,
                    playbackAllowed && currentItem && stabilityConnection == StabilityConnection.VALIDATED,
                    firstProgressReported, position, rawBufferMs, buffering, created.isPlaying, loading, load, transport)
                measurement.integritySample(integritySample)
                val starved = starvation.sample(System.nanoTime() / 1_000_000L, streamFormat,
                    playbackAllowed && currentItem && stabilityConnection == StabilityConnection.VALIDATED,
                    firstProgressReported, position, rawBufferMs, buffering, created.isPlaying, loading, load, transport)
                if (starved) measurement.starvationQualified()
                if (playbackAllowed && currentItem && firstProgressReported) {
                    measurement.sampleBuffer(created.totalBufferedDuration, selectedBitrateKbps(created.currentTracks))
                }
                if (!playbackAllowed || !currentItem || !created.isPlaying) {
                    format.interrupted()
                    previousPosition = position
                    previousVideoCounters = null
                    previousRenderedFrames = 0
                    if (playbackAllowed && currentItem && created.playbackState != Player.STATE_BUFFERING) {
                        measurement.observeOutput(false, created.totalBufferedDuration)
                    } else {
                        measurement.resetOutputProbe()
                    }
                    if (playbackAllowed) {
                        recovery.awaitingPlayback()
                        if (currentItem && !created.isPlaying && firstProgressReported) {
                            val blocker = LiveReadStallPolicy.blocker(streamFormat, buffering, loading,
                                rawBufferMs, System.nanoTime() / 1_000_000L, load, transport)
                            val result = if (blocker == LiveWatchdogBlocker.QUALIFIED) recovery.considerReadStall(true) else blocker
                            measurement.watchdogSample(result)
                            if (starved && recovery.considerBufferStarvation(true) == LiveWatchdogBlocker.EARLY_REQUESTED) {
                                starvation.accepted()
                            }
                            if (integritySample.qualified) {
                                val integrityResult = recovery.considerBufferIntegrity(true)
                                if (integrityResult == LiveWatchdogBlocker.EARLY_REQUESTED) integrity.accepted()
                            }
                        }
                    }
                    continue
                }

                val tracks = created.currentTracks
                val videoSelected = tracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
                val videoCounters = if (videoSelected) created.videoDecoderCounters else null
                videoCounters?.ensureUpdated()
                val renderedFrames = videoCounters?.renderedOutputBufferCount ?: 0
                val previousFrames = if (videoCounters === previousVideoCounters) previousRenderedFrames else 0
                // A missing/unattributable Analytics frame must not cause a false watchdog.
                // Require a delta on the SAME decoder counter across two current-item samples,
                // plus bytes from this source, before accepting progress without a frame event.
                val currentDecoderProgress = videoCounters != null && videoCounters === previousVideoCounters &&
                    renderedFrames > previousRenderedFrames && (attemptTransfer?.snapshot()?.bytes ?: 0L) > 0L
                val videoAdvanced = (firstFrameRecorded && renderedFrames > previousFrames) || currentDecoderProgress
                val outputAdvanced = if (videoSelected) videoAdvanced else tracks.isTypeSelected(C.TRACK_TYPE_AUDIO)
                if (position > previousPosition && outputAdvanced) {
                    measurement.observeOutput(true)
                    refreshCapabilitiesAfterOutput()
                    recovery.playbackAdvanced()
                    formatAudit.progress()
                    if (format.progress(SystemClock.elapsedRealtime(),
                            stabilityConnection == StabilityConnection.VALIDATED &&
                                LiveFormatReliability.canLearn(streamFormat, hls.snapshot())) &&
                        memoryKey != null && capabilities() == LiveFormatCapabilities.BOTH) {
                        format.memoryQueued(controller.formatMemory.remember(memoryKey, streamFormat))
                        publishFormat()
                    }
                    if (!firstProgressReported) {
                        firstProgressReported = true
                        measurement.formatOutputProgress()
                        hls.finishStartup()
                        if (videoSelected) notifyStarted()
                        onError(selected, null)
                    }
                } else {
                    measurement.observeOutput(false, created.totalBufferedDuration)
                    recovery.awaitingPlayback(outputSuspect = true)
                }
                previousPosition = position
                previousVideoCounters = videoCounters
                previousRenderedFrames = renderedFrames
            }
        }

        listener = object : Player.Listener {
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (!isCurrent() || timeline.isEmpty) return
                val index = created.currentMediaItemIndex
                if (index !in 0 until timeline.windowCount) return
                val window = timeline.getWindow(index, Timeline.Window())
                if (window.isPlaceholder || window.mediaItem.mediaId != mediaId) return
                val manifest = window.manifest as? HlsManifest ?: return
                val playlist = manifest.mediaPlaylist
                val sample = HlsWindowSample(window.durationMs, window.defaultPositionMs,
                    if (playlist.targetDurationUs > 0) playlist.targetDurationUs / 1_000L else -1L,
                    playlist.mediaSequence, playlist.segments.size, window.isDynamic,
                    window.isSeekable, window.isLive && !playlist.hasEndTag)
                val now = SystemClock.elapsedRealtime()
                hls.timeline(sample, now)
                if (!hls.needsDecision()) return
                // Only an initial selection, never an established session/reconnect or VOD resume.
                // The resource guard is checked immediately before requesting the optional seek.
                controller.checkBufferMemory(decision)
                val starting = !automatic && !(resume && !wasLive) && !firstFrameRecorded &&
                    !firstProgressReported && created.playbackState == Player.STATE_BUFFERING &&
                    !created.isPlaying && created.canPlayLive() &&
                    created.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
                val plan = hls.decide(decision.profile(), sample, created.currentPosition, starting, now)
                plan?.positionMs?.let { target ->
                    startupSeekPending = true
                    try { created.seekTo(target) } catch (_: IllegalStateException) {
                        startupSeekPending = false
                        hls.seekRejected()
                    } catch (_: IllegalArgumentException) {
                        startupSeekPending = false
                        hls.seekRejected()
                    }
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (!isCurrent()) return
                val buffering = playbackState == Player.STATE_BUFFERING
                val showBuffering = buffering && created.canPlayLive()
                onBuffering(selected, showBuffering)
                if (buffering) format.interrupted()
                if (showBuffering && firstProgressReported) hls.bufferingOnset(
                    SystemClock.elapsedRealtime(), created.currentLiveOffset, created.duration, created.currentPosition)
                if (showBuffering) health?.buffering(created.totalBufferedDuration, created.isLoading,
                    bufferAttempt?.loadingObservation()) else health?.bufferEnded()
                if (playbackState == Player.STATE_ENDED && created.playWhenReady) {
                    streamEnded()
                } else if (buffering) {
                    recovery.awaitingPlayback()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isCurrent()) measurement.resetStreamSample()
                if (!isPlaying && isCurrent()) {
                    format.interrupted()
                    recovery.awaitingPlayback()
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (isCurrent()) { integrity.reset(); starvation.reset() }
                if (isCurrent() && reason == Player.DISCONTINUITY_REASON_SEEK) {
                    if (startupSeekPending && !firstFrameRecorded && !firstProgressReported) {
                        startupSeekPending = false
                        measurement.resetStreamSample()
                        measurement.resetOutputProbe()
                    } else {
                        format.interrupted()
                        measurement.playbackSuspended()
                        recovery.resetStability()
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (isCurrent()) failed(error)
            }
        }.also(created::addListener)
        val showBuffering = created.canPlayLive()
        onBuffering(selected, showBuffering)
        if (showBuffering) health?.buffering()
        try {
            val attempt = LiveBufferAttempt(bufferSelection, automatic && recovery.playbackEstablished,
                decision, hls, measurement.allocatorLifecycle)
            bufferAttempt = attempt
            auditLastStarted = streamFormat
            formatAudit.start(auditFrom, streamFormat, afterFormat.reason)
            val transfer = measurement.newTransferAttempt().also { attemptTransfer = it }
            controller.playUrl(actualUrl, mediaId, selected.name, playWhenReady, attempt,
                transfer, onFirstFrame = {
                    if (isCurrent() && !firstFrameRecorded) {
                        firstFrameRecorded = true
                        hls.finishStartup()
                        startupSeekPending = false
                        measurement.firstFrame()?.let { elapsed ->
                            LoadTimings.recordMillis(LoadTimings.Stage.FIRST_FRAME, elapsed)
                        }
                        notifyStarted()
                    }
                }) {
                if (automatic) scope.launch {
                    if (isCurrent()) measurement.httpOpened()
                }
            }
            if (ownsAttempt()) {
                if (isCurrent() && resume && !wasLive && savedPosition > 0L) created.seekTo(savedPosition)
                if (created.canPlayLive()) recovery.awaitingPlayback()
                if (ownsAttempt()) progressJob = observePlayback()
            }
        } catch (error: CancellationException) {
            formatAudit.cancel()
            throw error
        } catch (error: RuntimeException) {
            failed(
                PlaybackException("Live player request failed", error, PlaybackException.ERROR_CODE_UNSPECIFIED),
                LivePlaybackErrorOrigin.PREPARE
            )
        }
    }

    private fun streamEnded() {
        failed(
            PlaybackException("Live stream ended", EOFException(), PlaybackException.ERROR_CODE_IO_UNSPECIFIED),
            LivePlaybackErrorOrigin.SOURCE_ENDED
        )
    }

    private fun failed(error: PlaybackException, origin: LivePlaybackErrorOrigin = LivePlaybackErrorOrigin.PLAYER) {
        val current = player ?: return
        if (!started || !isSelected(channel)) return
        val classified = LiveRecoveryErrors.classify(error, hasPlayedOrRetried = recovery.hasPlayedOrRetried)
        val runtimeRetry = origin == LivePlaybackErrorOrigin.PLAYER && !classified.retryable &&
            runtimeRetryBudget.claim(error.errorCode,
                error is ExoPlaybackException && error.type == ExoPlaybackException.TYPE_UNEXPECTED,
                error.cause, recovery.playbackEstablished, current.canPlayLive(),
                stabilityConnection == StabilityConnection.VALIDATED, playbackPreferences.reconnect,
                recovery.state.phase == LiveRecoveryPhase.NONE, classified.httpStatus)
        if (origin == LivePlaybackErrorOrigin.PLAYER) {
            mnstudio.apps.mnstreamx.player.LiveRuntimeFaultRecorder.record(error, current, runtimeRetry)
        }
        // Use the existing single retry scheduler. retireAttempt stops the failed source;
        // the next automatic attempt installs a fresh MediaSource on the same player.
        // No decoder/allocator is forcibly released and no format change is requested by 1004.
        val decision = if (runtimeRetry) classified.copy(retryable = true) else classified
        if (runtimeRetry) health?.runtimeRetryRequested()
        if (decision.httpStatus in setOf(401, 403, 429)) cancelCapabilityCheck()
        val errorOrigin = if (origin == LivePlaybackErrorOrigin.PLAYER &&
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        ) LivePlaybackErrorOrigin.NETWORK_TIMEOUT else origin
        val formatCause = when {
            origin == LivePlaybackErrorOrigin.SOURCE_ENDED -> LiveFormatReason.SOURCE_ENDED
            origin == LivePlaybackErrorOrigin.PLAYER && error.errorCode in 3001..3004 -> LiveFormatReason.CONTENT
            origin == LivePlaybackErrorOrigin.PLAYER &&
                error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> LiveFormatReason.BEHIND_WINDOW
            else -> null
        }
        formatAudit.failed(error.errorCode, decision.httpStatus)
        formatRun?.let { format ->
            val before = format.snapshot()
            if (format.updateCapabilities(capabilities())) formatAudit.blocked(before, format.snapshot())
            if (format.error(formatCause, decision.retryable, decision.httpStatus, decision.retryAfterMs,
                    stabilityConnection == StabilityConnection.VALIDATED, current.canPlayLive(),
                    SystemClock.elapsedRealtime()) || LiveFormatReliability.invalidatesAlternative(
                    before.original, before.current, decision.httpStatus)) {
                formatRoute?.memoryKey(captionAudio != null)?.let { key ->
                    controller.formatMemory.invalidate(key, format.current)
                }
            }
            if (formatRoute != null) formatAudit.error(format.snapshot(), formatCause, error.errorCode,
                decision.httpStatus, decision.retryable)
            publishFormat()
        }
        health?.error(
            retryAfterMs = decision.retryAfterMs,
            playbackAllowed = current.canPlayLive(),
            details = LivePlaybackError(errorOrigin, error.errorCode, decision.httpStatus, decision.retryable)
        )
        retireAttempt(PerformanceOutcome.FAILED)
        PlaybackDiagnostics.record(error)
        onBuffering(channel, false)
        onError(channel, error.errorCodeName)
        recovery.error(decision.retryable, decision.retryAfterMs,
            behindLiveWindow = origin == LivePlaybackErrorOrigin.PLAYER && decision.httpStatus == null &&
                error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW)
    }

    private fun stopProgressMonitor() {
        health?.resetStreamSample()
        progressJob?.cancel()
        progressJob = null
    }

    private fun retireAttempt(outcome: PerformanceOutcome = PerformanceOutcome.CANCELLED) {
        formatAudit.cancel()
        stopProgressMonitor()
        val created = player
        val previous = listener
        if (previous != null) {
            generation++
            listener = null
            created?.removeListener(previous)
        }
        controller.retireAttempt(outcome)
        if (previous != null && created != null &&
            created.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
        ) {
            // ExoPlayer.stop() abandons the focus request, preventing the focus-gain callback.
            created.stop()
        }
    }

    fun stop() {
        if (!started) return
        formatAudit.cancel()
        resetFormatForPermission()
        health?.finish(); health = null
        started = false; generation++
        networkJob?.cancel(); networkJob = null
        cancelCapabilityCheck()
        stabilityConnection = StabilityConnection.UNKNOWN
        stabilityNetworkHandle = null
        recovery.suspendForBackground()
        stopProgressMonitor()
        player?.let { current ->
            shouldPlay = current.playWhenReady
            savedPosition = current.currentPosition
            wasLive = current.currentTimeline.isEmpty || current.isCurrentMediaItemLive || !current.isCurrentMediaItemSeekable
            listener?.let(current::removeListener)
            permissionListener?.let(current::removeListener)
        }
        permissionListener = null
        listener = null; player = null
        controller.release()
    }

    // Formats can omit bitrate (especially TS). Never invent one from network throughput.
    private fun selectedBitrateKbps(tracks: androidx.media3.common.Tracks): Long? {
        var total = 0L
        var selected = false
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_VIDEO && group.type != C.TRACK_TYPE_AUDIO) continue
            // Adaptive groups may mark several eligible tracks; their summed rate is not meaningful.
            var groupBitrate: Int? = null
            for (index in 0 until group.length) {
                if (!group.isTrackSelected(index)) continue
                if (groupBitrate != null) return null
                val format = group.getTrackFormat(index)
                val bitrate = if (format.averageBitrate > 0) format.averageBitrate else format.peakBitrate
                if (bitrate <= 0) return null
                groupBitrate = bitrate
            }
            groupBitrate?.let { total += it; selected = true }
        }
        return if (selected) (total / 1_000).coerceAtLeast(1L) else null
    }

    private fun Player.canPlayLive(): Boolean =
        playWhenReady && playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE

    private companion object {
        const val PROGRESS_SAMPLE_MS = 1_000L
        const val MEMORY_CHECK_MS = 5_000L
    }
}
