package mnstudio.apps.mnstreamx.player.controller

import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.upstream.DefaultAllocator
import mnstudio.apps.mnstreamx.domain.performance.AdaptiveBufferDecision
import mnstudio.apps.mnstreamx.domain.performance.AdaptiveBufferLoading
import mnstudio.apps.mnstreamx.domain.performance.LiveBufferProfile
import mnstudio.apps.mnstreamx.domain.performance.LiveLoadObservation
import mnstudio.apps.mnstreamx.domain.performance.LiveTimelineIntegrity
import mnstudio.apps.mnstreamx.domain.performance.HlsLiveEdgeTelemetry
import mnstudio.apps.mnstreamx.domain.performance.LiveAllocatorLifecycle

/** The selection key is shared only by media items created for the same channel selection. */
internal class LiveBufferAttempt(val selection: Any, val afterInterruption: Boolean,
    val decision: AdaptiveBufferDecision? = null, val hls: HlsLiveEdgeTelemetry? = null,
    val allocatorLifecycle: LiveAllocatorLifecycle? = null) {
    private var firstLoadRecorded = false
    fun firstLoad(bytes: Int) {
        if (firstLoadRecorded) return
        firstLoadRecorded = true
        allocatorLifecycle?.firstLoad(bytes)
    }
    fun profile() = decision?.profile() ?: LiveBufferProfile.NORMAL

    @Volatile private var observation: LiveLoadObservation? = null
    fun loadingObservation() = observation
    // Same monotonic clock as LivePlaybackHealthRecorder, not wall time.
    fun recordLoading(allocatedBytes: Int, shouldLoad: Boolean, bufferedUs: Long) {
        val now = System.nanoTime() / 1_000_000L
        val prior = observation
        val bufferedMs = if (bufferedUs >= 0L) bufferedUs / 1_000L else null
        val suspicious = bufferedMs?.let(LiveTimelineIntegrity::suspicious) == true
        val priorSuspicious = prior?.bufferedMs?.let(LiveTimelineIntegrity::suspicious) == true
        if (prior == null || prior.shouldLoad != shouldLoad || suspicious != priorSuspicious || now - prior.atMs >= 1_000L) {
            observation = LiveLoadObservation(now, allocatedBytes, shouldLoad, bufferedMs)
        }
    }
}

/** One instance per live player. All state is owned by the playback thread. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class LiveLoadControl(
    private val nowMs: () -> Long = SystemClock::elapsedRealtime
) : DefaultLoadControl(
    DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE),
    LivePlaybackTuning.MIN_BUFFER_MS,
    LivePlaybackTuning.MAX_BUFFER_MS,
    LivePlaybackTuning.START_BUFFER_MS,
    LivePlaybackTuning.REBUFFER_MS,
    LivePlaybackTuning.TARGET_BUFFER_BYTES,
    false,
    0,
    false
) {
    private val period = Timeline.Period()
    private val window = Timeline.Window()
    private var windowUid: Any? = null
    private var bufferAttempt: LiveBufferAttempt? = null
    private var recoveryStartBuffered = false
    private var lastResumeMs: Long? = null
    private var lastResumeTargetMs = LivePlaybackTuning.REBUFFER_MS
    private var pendingTargetMs: Int? = null
    private var pendingSinceMs = 0L
    private var pendingOrdinaryStart = false
    private var startProfile = LiveBufferProfile.NORMAL
    private var loadingAttempt: LiveBufferAttempt? = null
    private var loadingProfile = LiveBufferProfile.NORMAL
    private var adaptiveLoading = false
    private var lifecycleAttempt: LiveBufferAttempt? = null

    override fun onPrepared(playerId: PlayerId) {
        val previous = lifecycleAttempt
        lifecycleAttempt = null
        val before = allocator.totalBytesAllocated
        resetAttempt()
        super.onPrepared(playerId)
        previous?.allocatorLifecycle?.reset(before, allocator.totalBytesAllocated)
    }

    override fun onStopped(playerId: PlayerId) {
        val previous = lifecycleAttempt
        lifecycleAttempt = null
        val before = allocator.totalBytesAllocated
        resetAttempt()
        super.onStopped(playerId)
        previous?.allocatorLifecycle?.reset(before, allocator.totalBytesAllocated)
    }

    override fun onReleased(playerId: PlayerId) {
        val previous = lifecycleAttempt
        lifecycleAttempt = null
        val before = allocator.totalBytesAllocated
        bufferAttempt = null
        resetAttempt()
        super.onReleased(playerId)
        previous?.allocatorLifecycle?.reset(before, allocator.totalBytesAllocated)
    }

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        if (!parameters.playWhenReady) pendingTargetMs = null
        // Keep the original loader's private state up to date for normal streams and
        // for a pressure-triggered downgrade. All adaptive state is per attempt.
        val normalLoading = super.shouldContinueLoading(parameters)
        val attempt = windowFor(parameters)?.mediaItem?.localConfiguration?.tag as? LiveBufferAttempt
        val profile = attempt?.profile() ?: LiveBufferProfile.NORMAL
        if (attempt !== loadingAttempt || profile != loadingProfile) {
            loadingAttempt = attempt
            loadingProfile = profile
            adaptiveLoading = normalLoading
        }
        val bytes = allocator.totalBytesAllocated
        if (attempt != null) {
            lifecycleAttempt = attempt
            attempt.firstLoad(bytes)
        }
        val result = if (profile == LiveBufferProfile.NORMAL) normalLoading else {
            adaptiveLoading = AdaptiveBufferLoading.shouldLoad(parameters.bufferedDurationUs,
                parameters.playbackSpeed, bytes, LivePlaybackTuning.TARGET_BUFFER_BYTES,
                profile, adaptiveLoading)
            adaptiveLoading
        }
        attempt?.recordLoading(bytes, result, parameters.bufferedDurationUs)
        return result
    }

    private fun windowFor(parameters: LoadControl.Parameters): Timeline.Window? {
        val timeline = parameters.timeline
        val index = timeline.getIndexOfPeriod(parameters.mediaPeriodId.periodUid)
        return if (index != C.INDEX_UNSET) {
            timeline.getWindow(timeline.getPeriod(index, period).windowIndex, window)
        } else null
    }

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
        if (!parameters.playWhenReady) {
            pendingTargetMs = null
            return super.shouldStartPlayback(parameters)
        }

        val periodUid = parameters.mediaPeriodId.periodUid
        val currentWindow = windowFor(parameters)
        val attempt = currentWindow?.mediaItem?.localConfiguration?.tag as? LiveBufferAttempt
        val currentWindowUid = currentWindow?.uid ?: periodUid
        if (attempt !== bufferAttempt || (attempt == null && windowUid != currentWindowUid)) {
            if (attempt == null || attempt.selection !== bufferAttempt?.selection) resetRebufferHistory()
            bufferAttempt = attempt
            windowUid = currentWindowUid
            pendingTargetMs = null
            recoveryStartBuffered = false
        }

        val profile = attempt?.profile() ?: LiveBufferProfile.NORMAL
        if (profile != startProfile) {
            startProfile = profile
            pendingTargetMs = null
            resetRebufferHistory()
        }
        val recoveryStart = attempt?.afterInterruption == true && !recoveryStartBuffered
        val ordinaryStart = !parameters.rebuffering && !recoveryStart
        if (ordinaryStart && profile == LiveBufferProfile.NORMAL) {
            pendingTargetMs = null
            return super.shouldStartPlayback(parameters)
        }

        val now = nowMs()
        if (pendingTargetMs != null && pendingOrdinaryStart != ordinaryStart) pendingTargetMs = null
        pendingOrdinaryStart = ordinaryStart
        val targetMs = pendingTargetMs ?: (if (ordinaryStart) profile.startMs else rebufferTargetMs(now, profile)).also {
            pendingTargetMs = it
            pendingSinceMs = now
        }
        // An isolated reconnect can start quickly. Its resume still counts toward a later interruption.
        val fastRecoveryStart = profile == LiveBufferProfile.NORMAL && recoveryStart &&
            !parameters.rebuffering && targetMs == LivePlaybackTuning.REBUFFER_MS
        if (fastRecoveryStart) {
            if (!super.shouldStartPlayback(parameters)) return false
        } else if (!hasEnoughToResume(parameters, currentWindow, targetMs, now, profile)) {
            return false
        }

        pendingTargetMs = null
        if (recoveryStart) recoveryStartBuffered = true
        if (!ordinaryStart) {
            lastResumeMs = now
            lastResumeTargetMs = targetMs
        }
        return true
    }

    private fun hasEnoughToResume(
        parameters: LoadControl.Parameters,
        currentWindow: Timeline.Window?,
        targetMs: Int,
        now: Long,
        profile: LiveBufferProfile
    ): Boolean {
        val targetUs = Util.msToUs(targetMs.toLong())
        // The source's target offset describes its preferred latency. Use the live window
        // itself to leave room for buffering without requiring media outside that window.
        val windowLimitUs = if (currentWindow != null && currentWindow.isLive && currentWindow.durationUs > 0) {
            val startupUs = Util.msToUs(LivePlaybackTuning.START_BUFFER_MS.toLong())
            minOf(currentWindow.durationUs, maxOf(currentWindow.durationUs / 2, startupUs))
        } else {
            Long.MAX_VALUE
        }
        val mediaTargetUs = minOf(
            Util.getMediaDurationForPlayoutDuration(targetUs, parameters.playbackSpeed),
            Util.msToUs(profile.maxMs.toLong()),
            windowLimitUs
        )
        if (parameters.bufferedDurationUs < mediaTargetUs) {
            if (allocator.totalBytesAllocated >= LivePlaybackTuning.TARGET_BUFFER_BYTES) {
                // Preserve normal behavior; adaptive never starts with an empty buffer
                // solely because the byte target has been reached.
                return profile == LiveBufferProfile.NORMAL || parameters.bufferedDurationUs >=
                    minOf(mediaTargetUs, Util.msToUs(LivePlaybackTuning.START_BUFFER_MS.toLong()))
            }
            // If the live edge is too close to build the extra cushion, resume using
            // Media3's normal threshold after a bounded wait once rendering can proceed.
            val fallbackUs = minOf(mediaTargetUs, Util.msToUs(LivePlaybackTuning.START_BUFFER_MS.toLong()))
            return now - pendingSinceMs >= LivePlaybackTuning.MAX_ADAPTIVE_WAIT_MS &&
                parameters.bufferedDurationUs >= fallbackUs && super.shouldStartPlayback(parameters)
        }
        return true
    }

    private fun rebufferTargetMs(now: Long, profile: LiveBufferProfile): Int {
        val lastResume = lastResumeMs ?: return profile.resumeMs
        if (now - lastResume >= LivePlaybackTuning.REBUFFER_REPEAT_WINDOW_MS) return profile.resumeMs
        return if (lastResumeTargetMs == profile.resumeMs) profile.repeatMs else profile.frequentMs
    }

    private fun resetRebufferHistory() {
        lastResumeMs = null
        lastResumeTargetMs = LivePlaybackTuning.REBUFFER_MS
    }

    private fun resetAttempt() {
        if (bufferAttempt == null) resetRebufferHistory()
        windowUid = null
        pendingTargetMs = null
        recoveryStartBuffered = false
        loadingAttempt = null
        loadingProfile = LiveBufferProfile.NORMAL
        adaptiveLoading = false
    }
}
