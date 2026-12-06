package mnstudio.apps.mnstreamx.domain.performance

/** All values describe media time relative to the current HLS window, not wall-clock time. */
internal data class HlsWindowSample(
    val durationMs: Long,
    val defaultPositionMs: Long,
    val targetSegmentMs: Long,
    val mediaSequence: Long,
    val segmentCount: Int,
    val dynamic: Boolean,
    val seekable: Boolean,
    val live: Boolean
)

enum class HlsEdgeReason {
    WAITING_TIMELINE, NORMAL_PROFILE, NOT_LIVE, UNSAFE_WINDOW, NO_HEADROOM,
    ALREADY_BEHIND, NOT_STARTING, SEEK_REQUESTED, SEEK_REJECTED
}

internal data class HlsEdgePlan(val reason: HlsEdgeReason, val positionMs: Long? = null,
    val extraMs: Long = 0L)

/** Never seek forward, before the oldest safe segment, or while playback is established.
 * Reserve is relative to the source default start, not an absolute clock offset. */
internal object HlsLiveEdgePolicy {
    fun plan(profile: LiveBufferProfile, window: HlsWindowSample, positionMs: Long,
        starting: Boolean): HlsEdgePlan {
        fun skip(reason: HlsEdgeReason) = HlsEdgePlan(reason)
        if (profile == LiveBufferProfile.NORMAL) return skip(HlsEdgeReason.NORMAL_PROFILE)
        if (!window.live || !window.dynamic) return skip(HlsEdgeReason.NOT_LIVE)
        if (!starting) return skip(HlsEdgeReason.NOT_STARTING)
        val segment = window.targetSegmentMs
        val duration = window.durationMs
        val default = window.defaultPositionMs
        if (!window.seekable || segment !in 500L..60_000L || duration !in 1L..604_800_000L ||
            default !in 0L..duration || positionMs !in 0L..duration || window.segmentCount < 3) {
            return skip(HlsEdgeReason.UNSAFE_WINDOW)
        }
        val desired = if (profile == LiveBufferProfile.HIGH) minOf(segment, 10_000L)
            else minOf(2L * segment, 20_000L)
        // Leave at least one target segment behind the seek point; don't chase an expiring playlist edge.
        val oldestSafe = segment
        val extra = minOf(desired, default - oldestSafe)
        if (extra < 1_000L) return skip(HlsEdgeReason.NO_HEADROOM)
        val target = default - extra
        if (positionMs - target < 1_000L) return skip(HlsEdgeReason.ALREADY_BEHIND)
        return HlsEdgePlan(HlsEdgeReason.SEEK_REQUESTED, target, extra)
    }
}

/** Per-attempt, bounded, privacy-safe telemetry. No playlist URLs, media timestamps or segment IDs exported. */
data class HlsLiveEdgeDetail(
    val confirmed: Boolean = false,
    val windowMs: Long? = null, val defaultPositionMs: Long? = null, val targetSegmentMs: Long? = null,
    val segmentCount: Int = 0, val live: Boolean = false, val seekable: Boolean = false,
    val timelineUpdates: Int = 0, val playlistAdvances: Int = 0, val playlistAdvanceMaxMs: Long = 0,
    val offsetSamples: Int = 0, val offsetMinMs: Long? = null, val offsetLastMs: Long? = null,
    val offsetMaxMs: Long? = null,
    val reason: HlsEdgeReason = HlsEdgeReason.WAITING_TIMELINE, val extraMs: Long = 0,
    val seekPositionMs: Long? = null,
    val manifestLoads: Int = 0, val manifestMaxMs: Long = 0,
    val mediaLoads: Int = 0, val mediaMaxMs: Long = 0,
    val mediaIntervalMaxMs: Long = 0, val mediaIdleMaxMs: Long = 0,
    val bufferingSamples: Int = 0, val bufferingSinceMediaMaxMs: Long? = null,
    val bufferingOffsetMinMs: Long? = null,
    val windowDistanceSamples: Int = 0, val windowDistanceMinMs: Long? = null,
    val windowDistanceLastMs: Long? = null, val windowDistanceMaxMs: Long? = null,
    val bufferingWindowDistanceMinMs: Long? = null,
    val decisionEvaluations: Int = 0, val decisionDeferred: Int = 0,
    val manifestErrors: Int = 0, val manifestCancelled: Int = 0,
    val manifestUnsuccessfulMaxMs: Long = 0
)

internal class HlsLiveEdgeTelemetry {
    private var detail = HlsLiveEdgeDetail()
    private var lastSequence: Long? = null
    private var lastSegmentCount = 0
    private var lastWindowMs = 0L
    private var lastAdvanceAt: Long? = null
    private var lastMediaEnd: Long? = null
    private var decided = false
    private var firstDecisionAt: Long? = null
    private var closed = false

    @Synchronized fun timeline(window: HlsWindowSample, nowMs: Long) {
        if (closed) return
        val changed = lastSequence != null && (lastSequence != window.mediaSequence ||
            lastSegmentCount != window.segmentCount || lastWindowMs != window.durationMs)
        val advanced = changed && (window.mediaSequence > (lastSequence ?: window.mediaSequence) ||
            (window.mediaSequence == lastSequence && (window.segmentCount > lastSegmentCount ||
                window.durationMs > lastWindowMs)))
        val gap = if (advanced) lastAdvanceAt?.let { delta(it, nowMs) } ?: 0L else 0L
        if (lastSequence == null || advanced || changed) lastAdvanceAt = nowMs
        lastSequence = window.mediaSequence
        lastSegmentCount = window.segmentCount
        lastWindowMs = window.durationMs
        detail = detail.copy(confirmed = true, windowMs = valid(window.durationMs),
            defaultPositionMs = valid(window.defaultPositionMs), targetSegmentMs = valid(window.targetSegmentMs),
            segmentCount = window.segmentCount.coerceIn(0, 100_000), live = window.live,
            seekable = window.seekable, timelineUpdates = inc(detail.timelineUpdates),
            playlistAdvances = if (advanced) inc(detail.playlistAdvances) else detail.playlistAdvances,
            playlistAdvanceMaxMs = maxOf(detail.playlistAdvanceMaxMs, gap))
    }

    @Synchronized fun needsDecision() = !closed && !decided

    /** Re-evaluate only transient window limitations during startup. At most one seek request. */
    @Synchronized fun decide(profile: LiveBufferProfile, window: HlsWindowSample, positionMs: Long,
        starting: Boolean, nowMs: Long = 0L): HlsEdgePlan? {
        if (closed || decided) return null
        val first = firstDecisionAt ?: nowMs.also { firstDecisionAt = it }
        // Never delay actual playback waiting for the playlist to grow.
        val withinBudget = nowMs - first in 0..12_000L && detail.decisionEvaluations < 3
        if (!withinBudget) { decided = true; return null }
        return HlsLiveEdgePolicy.plan(profile, window, positionMs, starting).also { plan ->
            val evaluations = inc(detail.decisionEvaluations)
            val defer = starting && window.live && window.dynamic && evaluations < 3 &&
                nowMs - first < 12_000L && (plan.reason == HlsEdgeReason.UNSAFE_WINDOW ||
                    plan.reason == HlsEdgeReason.NO_HEADROOM)
            decided = !defer
            detail = detail.copy(reason = plan.reason, extraMs = plan.extraMs, seekPositionMs = plan.positionMs,
                decisionEvaluations = evaluations, decisionDeferred = if (defer) inc(detail.decisionDeferred) else detail.decisionDeferred)
        }
    }

    @Synchronized fun finishStartup() { decided = true }

    private fun distance(durationMs: Long, positionMs: Long): Long? {
        if (!detail.confirmed || !detail.live) return null
        val duration = valid(durationMs) ?: return null
        if (duration == 0L || positionMs !in 0L..duration) return null
        return duration - positionMs
    }

    /** Relative media-window distance, not absolute broadcast latency. */
    @Synchronized fun windowDistance(durationMs: Long, positionMs: Long) {
        if (closed) return
        val value = distance(durationMs, positionMs) ?: return
        detail = detail.copy(windowDistanceSamples = inc(detail.windowDistanceSamples),
            windowDistanceLastMs = value, windowDistanceMinMs = minOf(detail.windowDistanceMinMs ?: value, value),
            windowDistanceMaxMs = maxOf(detail.windowDistanceMaxMs ?: value, value))
    }

    @Synchronized fun manifestUnsuccessful(durationMs: Long, cancelled: Boolean) {
        if (closed || durationMs !in 0..MAX_MS) return
        detail = detail.copy(manifestErrors = if (cancelled) detail.manifestErrors else inc(detail.manifestErrors),
            manifestCancelled = if (cancelled) inc(detail.manifestCancelled) else detail.manifestCancelled,
            manifestUnsuccessfulMaxMs = maxOf(detail.manifestUnsuccessfulMaxMs, durationMs))
    }

    @Synchronized fun seekRejected() {
        if (!closed && detail.reason == HlsEdgeReason.SEEK_REQUESTED) {
            detail = detail.copy(reason = HlsEdgeReason.SEEK_REJECTED)
        }
    }

    @Synchronized fun offset(valueMs: Long) {
        if (closed || !detail.confirmed) return
        val offset = valid(valueMs) ?: return
        detail = detail.copy(offsetSamples = inc(detail.offsetSamples), offsetLastMs = offset,
            offsetMinMs = minOf(detail.offsetMinMs ?: offset, offset),
            offsetMaxMs = maxOf(detail.offsetMaxMs ?: offset, offset))
    }

    /** Media3 load completion timestamps and durations; idle is an inferred gap between media loads.
     * It includes manifest waits, scheduling, and normal buffering; it is not server publication delay. */
    @Synchronized fun loadCompleted(manifest: Boolean, endMs: Long, durationMs: Long) {
        if (closed || endMs < 0 || durationMs !in 0..MAX_MS || durationMs > endMs) return
        if (manifest) {
            detail = detail.copy(manifestLoads = inc(detail.manifestLoads), manifestMaxMs = maxOf(detail.manifestMaxMs, durationMs))
            return
        }
        val prior = lastMediaEnd
        if (prior != null && endMs < prior) return
        val interval = prior?.let { delta(it, endMs) } ?: 0L
        val idle = prior?.let { delta(it, endMs - durationMs) } ?: 0L
        lastMediaEnd = endMs
        detail = detail.copy(mediaLoads = inc(detail.mediaLoads), mediaMaxMs = maxOf(detail.mediaMaxMs, durationMs),
            mediaIntervalMaxMs = maxOf(detail.mediaIntervalMaxMs, interval), mediaIdleMaxMs = maxOf(detail.mediaIdleMaxMs, idle))
    }

    @Synchronized fun bufferingOnset(nowMs: Long, offsetMs: Long, durationMs: Long = -1L, positionMs: Long = -1L) {
        if (closed || !detail.confirmed) return
        val elapsed = lastMediaEnd?.takeIf { it <= nowMs }?.let { delta(it, nowMs) }
        val offset = valid(offsetMs)
        val relative = distance(durationMs, positionMs)
        detail = detail.copy(bufferingWindowDistanceMinMs = relative?.let { minOf(detail.bufferingWindowDistanceMinMs ?: it, it) } ?: detail.bufferingWindowDistanceMinMs,
            bufferingSamples = inc(detail.bufferingSamples),
            bufferingSinceMediaMaxMs = elapsed?.let { maxOf(detail.bufferingSinceMediaMaxMs ?: it, it) }
                ?: detail.bufferingSinceMediaMaxMs,
            bufferingOffsetMinMs = offset?.let { minOf(detail.bufferingOffsetMinMs ?: it, it) }
                ?: detail.bufferingOffsetMinMs)
    }

    @Synchronized fun close() { closed = true }
    @Synchronized fun snapshot() = detail

    private fun valid(value: Long) = value.takeIf { it in 0..MAX_MS }
    private fun delta(start: Long, end: Long) = (end - start).coerceIn(0L, MAX_MS)
    private fun inc(value: Int) = if (value == Int.MAX_VALUE) value else value + 1
    private companion object { const val MAX_MS = 604_800_000L }
}