package mnstudio.apps.mnstreamx.domain.performance

import java.net.URI
import mnstudio.apps.mnstreamx.domain.model.LiveRecoveryPhase
import mnstudio.apps.mnstreamx.domain.model.LiveRecoveryPolicyEvent

/** URL hint only, not a verified container or protocol. Never retain the URL. */
enum class LiveStreamFormatHint { UNKNOWN, TS, HLS, DASH;
    companion object {
        fun from(url: String): LiveStreamFormatHint = try {
            val uri = URI(url)
            val output = uri.rawQuery.orEmpty().split('&').firstOrNull {
                it.substringBefore('=') == "output"
            }?.substringAfter('=', "")
            when {
                output.equals("m3u8", true) || output.equals("hls", true) -> HLS
                uri.path.orEmpty().endsWith(".m3u8", true) -> HLS
                uri.path.orEmpty().endsWith(".mpd", true) -> DASH
                uri.path.orEmpty().endsWith(".ts", true) || output.equals("ts", true) -> TS
                else -> UNKNOWN
            }
        } catch (_: Exception) { UNKNOWN }
    }
}

data class LiveTransportDetail(
    val gapCount: Int = 0, val gapTotalMs: Long = 0, val gapMaxMs: Long = 0,
    val openGapMs: Long = 0, val headersCount: Int = 0, val headersMaxMs: Long = 0,
    val noHeadersCount: Int = 0, val noHeadersMaxMs: Long = 0, val bodyActive: Boolean = false,
    val afterHeadersCount: Int = 0, val afterHeadersMaxMs: Long = 0,
    val pendingReads: Int = 0, val pendingReadMs: Long = 0,
    val finishedReads: Int = 0, val slowReads: Int = 0, val readMaxMs: Long = 0
)

/** Called only under the transfer meter lock. Gaps are aggregate callback silence,
 * not packet timestamps; no idle time between body transfers is counted. */
internal class LiveTransportDetailMeter {
    private var lastActivity: Long? = null
    private var gaps = 0
    private var gapTotal = 0L
    private var gapMax = 0L
    private var headers = 0
    private var headersMax = 0L
    private var noHeaders = 0
    private var noHeadersMax = 0L
    private var afterHeadersCount = 0
    private var afterHeadersMaxMs = 0L

    fun bodyStarted(now: Long) { lastActivity = now }
    fun bodyBytes(now: Long) { finishGap(now); lastActivity = now }
    fun bodyEnded(now: Long) { finishGap(now); lastActivity = null }
    private fun finishGap(now: Long) {
        val elapsed = lastActivity?.let { boundedElapsed(it, now) } ?: return
        if (elapsed < 2_000L) return
        gaps = increment(gaps)
        gapTotal = boundedTotal(gapTotal, elapsed)
        gapMax = maxOf(gapMax, elapsed)
    }
    fun responseHeaders(elapsedMs: Long) {
        headers = increment(headers)
        headersMax = maxOf(headersMax, elapsedMs.coerceIn(0L, LIVE_TELEMETRY_MAX_MS))
    }
    fun endedWithoutHeaders(elapsedMs: Long) {
        noHeaders = increment(noHeaders)
        noHeadersMax = maxOf(noHeadersMax, elapsedMs.coerceIn(0L, LIVE_TELEMETRY_MAX_MS))
    }
    fun afterHeadersCompleted(elapsedMs: Long) {
        afterHeadersCount = increment(afterHeadersCount)
        afterHeadersMaxMs = maxOf(afterHeadersMaxMs, elapsedMs.coerceIn(0L, LIVE_TELEMETRY_MAX_MS))
    }
    fun snapshot(now: Long) = LiveTransportDetail(gaps, gapTotal, gapMax,
        lastActivity?.let { boundedElapsed(it, now) } ?: 0L,
        headers, headersMax, noHeaders, noHeadersMax, lastActivity != null, afterHeadersCount, afterHeadersMaxMs)
}

/** One immutable sample of the actual LoadControl decision; shared across threads. */
internal data class LiveLoadObservation(val atMs: Long, val allocatedBytes: Int, val shouldLoad: Boolean,
    val bufferedMs: Long? = null)

/** One selection's bounded telemetry. Transport fields belong to the last attempt only. */
data class LiveStreamDetail(
    val format: LiveStreamFormatHint = LiveStreamFormatHint.UNKNOWN,
    val transport: LiveTransportDetail? = null,
    val samples: Int = 0, val observedMs: Long = 0, val progressMs: Long = 0,
    val lastSampleOffsetMs: Long? = null,
    val drainSamples: Int = 0, val maxDrainMs: Long = 0, val maxDrainRateMsPerSec: Long = 0,
    val loadingSamples: Int = 0, val bufferingSamples: Int = 0,
    val lowLoadingSamples: Int = 0, val lowIdleSamples: Int = 0,
    val allocationSamples: Int = 0, val allocatedLastBytes: Int? = null, val allocatedPeakBytes: Int? = null,
    val atTargetSamples: Int = 0, val loadRequestedSamples: Int = 0, val loadStoppedLowSamples: Int = 0,
    val bufferOnsets: Int = 0, val onsetLowBuffer: Int = 0, val onsetActiveBody: Int = 0,
    val onsetBodyGap: Int = 0, val onsetLoading: Int = 0, val onsetUnknownLoading: Int = 0,
    val onsetAtTarget: Int = 0, val onsetLoadStopped: Int = 0, val onsetUnknownAlloc: Int = 0,
    val lastRecoveryPhase: LiveRecoveryPhase = LiveRecoveryPhase.NONE,
    val scheduled: Int = 0, val connecting: Int = 0, val waitingNetwork: Int = 0, val failed: Int = 0,
    val watchdogErrors: Int = 0, val networkTimeoutErrors: Int = 0, val nonRetryableErrors: Int = 0,
    val stableResets: Int = 0, val windowPriorityRequests: Int = 0,
    val suspiciousBufferSamples: Int = 0, val suspiciousBufferMaxMs: Long? = null,
    val plausibleBufferSamples: Int = 0, val plausibleBufferMinMs: Long? = null,
    val plausibleBufferMaxMs: Long? = null, val suspiciousLoadSamples: Int = 0,
    val suspiciousLoadStoppedSamples: Int = 0, val suspiciousLoadMaxMs: Long? = null,
    val idleBodyGapSamples: Int = 0, val pendingReadSamples: Int = 0, val blockedReadSamples: Int = 0,
    val earlyWatchdogs: Int = 0, val contentErrors: Int = 0, val sourceEnds: Int = 0,
    val windowErrors: Int = 0, val positionJumpSamples: Int = 0, val positionJumpMaxMs: Long = 0
)

/** Application-thread samples, no jobs, no per-sample history, no control decisions.
 * Adjacent playing samples establish observed progress, independent of frame counter jitter. */
internal class LiveStreamTelemetry(private val startedAt: Long) {
    private data class Sample(val at: Long, val position: Long, val buffer: Long?, val playing: Boolean)
    private var previous: Sample? = null
    private var value = LiveStreamDetail()

    fun format(hint: LiveStreamFormatHint) { value = value.copy(format = hint) }
    fun resetSample() { previous = null }
    fun sample(now: Long, position: Long, buffer: Long, playing: Boolean, buffering: Boolean,
        loading: Boolean, load: LiveLoadObservation?, transport: LiveTransportDetail? = null) {
        if (position < 0 || buffer < 0) { resetSample(); return }
        val prior = previous
        val dt = prior?.let { now - it.at } ?: 0L
        val contiguous = dt in 1..2_500L
        // Bound by elapsed time to exclude seeks and large discontinuities.
        val adjacentPlaying = prior != null && contiguous && prior.playing && playing
        val delta = prior?.let { position - it.position } ?: 0L
        val progress = adjacentPlaying && delta in 1..(dt * 3)
        // A position jump is a clue, not direct evidence about transport PTS/DTS.
        val jump = adjacentPlaying && (delta < 0 || delta > dt * 3)
        val plausible = buffer.takeIf(LiveTimelineIntegrity::plausible)
        val priorBuffer = prior?.buffer
        val drop = if (progress && priorBuffer != null && plausible != null)
            (priorBuffer - plausible).coerceAtLeast(0L) else 0L
        val low = plausible != null && plausible < 2_000L
        val allocation = load?.takeIf { now - it.atMs in 0..2_500L && it.allocatedBytes >= 0 }
        val bytes = allocation?.allocatedBytes
        val suspiciousLoad = allocation?.bufferedMs?.takeIf(LiveTimelineIntegrity::suspicious)
        val suspiciousBuffer = buffer.takeIf(LiveTimelineIntegrity::suspicious)
        value = value.copy(
            samples = increment(value.samples),
            observedMs = boundedTotal(value.observedMs, if (contiguous) dt else 0L),
            progressMs = boundedTotal(value.progressMs, if (progress) dt else 0L),
            lastSampleOffsetMs = boundedElapsed(startedAt, now),
            drainSamples = incrementIf(value.drainSamples, drop > 0),
            maxDrainMs = maxOf(value.maxDrainMs, drop),
            maxDrainRateMsPerSec = maxOf(value.maxDrainRateMsPerSec, if (drop > 0) drop * 1_000 / dt else 0L),
            loadingSamples = incrementIf(value.loadingSamples, loading),
            bufferingSamples = incrementIf(value.bufferingSamples, buffering),
            lowLoadingSamples = incrementIf(value.lowLoadingSamples, low && loading),
            lowIdleSamples = incrementIf(value.lowIdleSamples, low && !loading),
            allocationSamples = incrementIf(value.allocationSamples, allocation != null),
            allocatedLastBytes = bytes ?: value.allocatedLastBytes,
            allocatedPeakBytes = bytes?.let { maxOf(value.allocatedPeakBytes ?: it, it) } ?: value.allocatedPeakBytes,
            atTargetSamples = incrementIf(value.atTargetSamples, bytes != null && bytes >= 24 * 1024 * 1024),
            loadRequestedSamples = incrementIf(value.loadRequestedSamples, allocation?.shouldLoad == true),
            loadStoppedLowSamples = incrementIf(value.loadStoppedLowSamples, low && allocation?.shouldLoad == false),
            positionJumpSamples = incrementIf(value.positionJumpSamples, jump),
            positionJumpMaxMs = maxOf(value.positionJumpMaxMs, if (jump) kotlin.math.abs(delta) else 0L),
            suspiciousBufferSamples = incrementIf(value.suspiciousBufferSamples, suspiciousBuffer != null),
            suspiciousBufferMaxMs = suspiciousBuffer?.let { maxOf(value.suspiciousBufferMaxMs ?: it, it) } ?: value.suspiciousBufferMaxMs,
            plausibleBufferSamples = incrementIf(value.plausibleBufferSamples, plausible != null),
            plausibleBufferMinMs = plausible?.let { minOf(value.plausibleBufferMinMs ?: it, it) } ?: value.plausibleBufferMinMs,
            plausibleBufferMaxMs = plausible?.let { maxOf(value.plausibleBufferMaxMs ?: it, it) } ?: value.plausibleBufferMaxMs,
            suspiciousLoadSamples = incrementIf(value.suspiciousLoadSamples, suspiciousLoad != null),
            suspiciousLoadStoppedSamples = incrementIf(value.suspiciousLoadStoppedSamples, suspiciousLoad != null && !allocation.shouldLoad),
            suspiciousLoadMaxMs = suspiciousLoad?.let { maxOf(value.suspiciousLoadMaxMs ?: it, it) } ?: value.suspiciousLoadMaxMs,
            idleBodyGapSamples = incrementIf(value.idleBodyGapSamples, transport?.bodyActive == true && transport.pendingReads == 0 && transport.openGapMs >= 2_000L),
            pendingReadSamples = incrementIf(value.pendingReadSamples, transport != null && transport.pendingReads > 0),
            blockedReadSamples = incrementIf(value.blockedReadSamples, transport != null && transport.pendingReadMs >= 2_000L)
        )
        previous = Sample(now, position, plausible, playing)
    }

    /** Capture the first accepted post-start buffering event, not a later poll. Retry preparation may lack measurements. */
    fun bufferingOnset(now: Long, buffer: Long?, loading: Boolean?, load: LiveLoadObservation?,
        transport: LiveTransportDetail?) {
        val allocation = load?.takeIf { now - it.atMs in 0..2_500L && it.allocatedBytes >= 0 }
        value = value.copy(
            bufferOnsets = increment(value.bufferOnsets),
            onsetLowBuffer = incrementIf(value.onsetLowBuffer, buffer != null && buffer in 0 until 2_000L),
            onsetActiveBody = incrementIf(value.onsetActiveBody, transport?.bodyActive == true),
            onsetBodyGap = incrementIf(value.onsetBodyGap, transport != null && transport.openGapMs >= 2_000L),
            onsetLoading = incrementIf(value.onsetLoading, loading == true),
            onsetUnknownLoading = incrementIf(value.onsetUnknownLoading, loading == null),
            onsetAtTarget = incrementIf(value.onsetAtTarget, allocation != null && allocation.allocatedBytes >= 24 * 1024 * 1024),
            onsetLoadStopped = incrementIf(value.onsetLoadStopped, allocation?.shouldLoad == false),
            onsetUnknownAlloc = incrementIf(value.onsetUnknownAlloc, allocation == null)
        )
    }

    fun phase(phase: LiveRecoveryPhase) {
        if (phase == value.lastRecoveryPhase) return
        value = value.copy(lastRecoveryPhase = phase,
            scheduled = incrementIf(value.scheduled, phase == LiveRecoveryPhase.SCHEDULED),
            connecting = incrementIf(value.connecting, phase == LiveRecoveryPhase.CONNECTING),
            waitingNetwork = incrementIf(value.waitingNetwork, phase == LiveRecoveryPhase.WAITING_NETWORK),
            failed = incrementIf(value.failed, phase == LiveRecoveryPhase.FAILED))
    }

    fun policy(event: LiveRecoveryPolicyEvent) {
        value = value.copy(stableResets = incrementIf(value.stableResets, event == LiveRecoveryPolicyEvent.STABLE_RESET),
            windowPriorityRequests = incrementIf(value.windowPriorityRequests, event == LiveRecoveryPolicyEvent.WINDOW_PRIORITY),
            earlyWatchdogs = incrementIf(value.earlyWatchdogs, event == LiveRecoveryPolicyEvent.READ_STALL_WATCHDOG))
    }

    fun error(error: LivePlaybackError?) {
        resetSample()
        if (error == null) return
        value = value.copy(watchdogErrors = incrementIf(value.watchdogErrors, error.origin == LivePlaybackErrorOrigin.WATCHDOG),
            networkTimeoutErrors = incrementIf(value.networkTimeoutErrors, error.origin == LivePlaybackErrorOrigin.NETWORK_TIMEOUT),
            nonRetryableErrors = incrementIf(value.nonRetryableErrors, !error.retryable),
            contentErrors = incrementIf(value.contentErrors, error.origin == LivePlaybackErrorOrigin.PLAYER && error.httpStatus == null && error.code in 3001..3004),
            sourceEnds = incrementIf(value.sourceEnds, error.origin == LivePlaybackErrorOrigin.SOURCE_ENDED),
            windowErrors = incrementIf(value.windowErrors, error.origin == LivePlaybackErrorOrigin.PLAYER && error.httpStatus == null && error.code == 1002))
    }
    fun snapshot(transport: LiveTransportDetail?) = value.copy(transport = transport)
}

private const val LIVE_TELEMETRY_MAX_MS = 604_800_000L
private fun boundedElapsed(start: Long, end: Long) = (end - start).coerceIn(0L, LIVE_TELEMETRY_MAX_MS)
private fun boundedTotal(a: Long, b: Long) = (a + b).coerceAtMost(LIVE_TELEMETRY_MAX_MS)
private fun increment(value: Int) = if (value == Int.MAX_VALUE) value else value + 1
private fun incrementIf(value: Int, condition: Boolean) = if (condition) increment(value) else value