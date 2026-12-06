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
    val afterHeadersCount: Int = 0, val afterHeadersMaxMs: Long = 0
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
internal data class LiveLoadObservation(val atMs: Long, val allocatedBytes: Int, val shouldLoad: Boolean)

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
    val stableResets: Int = 0, val windowPriorityRequests: Int = 0
)

/** Application-thread samples, no jobs, no per-sample history, no control decisions.
 * Adjacent playing samples establish observed progress, independent of frame counter jitter. */
internal class LiveStreamTelemetry(private val startedAt: Long) {
    private data class Sample(val at: Long, val position: Long, val buffer: Long, val playing: Boolean)
    private var previous: Sample? = null
    private var value = LiveStreamDetail()

    fun format(hint: LiveStreamFormatHint) { value = value.copy(format = hint) }
    fun resetSample() { previous = null }
    fun sample(now: Long, position: Long, buffer: Long, playing: Boolean, buffering: Boolean,
        loading: Boolean, load: LiveLoadObservation?) {
        if (position < 0 || buffer < 0) { resetSample(); return }
        val prior = previous
        val dt = prior?.let { now - it.at } ?: 0L
        val contiguous = dt in 1..2_500L
        // Bound by elapsed time to exclude seeks and large discontinuities.
        val progress = prior != null && contiguous && prior.playing && playing &&
            position - prior.position in 1..(dt * 3)
        val drop = if (progress && prior != null) (prior.buffer - buffer).coerceIn(0L, LIVE_TELEMETRY_MAX_MS) else 0L
        val low = buffer < 2_000L
        val allocation = load?.takeIf { now - it.atMs in 0..2_500L && it.allocatedBytes >= 0 }
        val bytes = allocation?.allocatedBytes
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
            loadStoppedLowSamples = incrementIf(value.loadStoppedLowSamples, low && allocation?.shouldLoad == false)
        )
        previous = Sample(now, position, buffer, playing)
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
            windowPriorityRequests = incrementIf(value.windowPriorityRequests, event == LiveRecoveryPolicyEvent.WINDOW_PRIORITY))
    }

    fun error(error: LivePlaybackError?) {
        resetSample()
        if (error == null) return
        value = value.copy(watchdogErrors = incrementIf(value.watchdogErrors, error.origin == LivePlaybackErrorOrigin.WATCHDOG),
            networkTimeoutErrors = incrementIf(value.networkTimeoutErrors, error.origin == LivePlaybackErrorOrigin.NETWORK_TIMEOUT),
            nonRetryableErrors = incrementIf(value.nonRetryableErrors, !error.retryable))
    }
    fun snapshot(transport: LiveTransportDetail?) = value.copy(transport = transport)
}

private const val LIVE_TELEMETRY_MAX_MS = 604_800_000L
private fun boundedElapsed(start: Long, end: Long) = (end - start).coerceIn(0L, LIVE_TELEMETRY_MAX_MS)
private fun boundedTotal(a: Long, b: Long) = (a + b).coerceAtMost(LIVE_TELEMETRY_MAX_MS)
private fun increment(value: Int) = if (value == Int.MAX_VALUE) value else value + 1
private fun incrementIf(value: Int, condition: Boolean) = if (condition) increment(value) else value