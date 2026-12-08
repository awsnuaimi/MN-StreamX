package mnstudio.apps.mnstreamx.domain.performance

/** Same-attempt evidence, never a correction of timestamps or allocator limits. */
internal class LiveBufferIntegrityGuard {
    private var lastSuspectAt: Long? = null
    private var previousAt: Long? = null
    private var previousPosition: Long? = null
    private var wasBuffering = false
    private var consecutive = 0
    private var lastDecisionAt: Long? = null
    private var distinctDecisions = 0
    private var used = false

    data class Sample(val correlationMs: Long?, val qualified: Boolean)

    fun reset() {
        lastSuspectAt = null
        previousAt = null
        previousPosition = null
        wasBuffering = false
        consecutive = 0
        distinctDecisions = 0
        lastDecisionAt = null
        // The one-shot budget survives seeks/permission changes within this attempt.
    }

    fun accepted() { used = true }

    fun sample(now: Long, format: LiveStreamFormatHint, allowed: Boolean, established: Boolean,
        position: Long, rawBufferMs: Long, buffering: Boolean, playing: Boolean, loading: Boolean,
        load: LiveLoadObservation?, transport: LiveTransportDetail?): Sample {
        if (!allowed || !established || format != LiveStreamFormatHint.TS || position < 0) {
            reset()
            return Sample(null, false)
        }
        val adjacent = previousAt?.let { now - it in 1L..2_500L } == true
        if (!adjacent) {
            reset()
        }
        val fresh = load?.takeIf { now - it.atMs in 0L..2_500L }
        val suspectStop = fresh != null && !fresh.shouldLoad &&
            fresh.bufferedMs?.let(LiveTimelineIntegrity::suspicious) == true &&
            LiveTimelineIntegrity.suspicious(rawBufferMs)
        if (suspectStop) lastSuspectAt = now
        val correlation = if (buffering && !wasBuffering) {
            lastSuspectAt?.let { now - it }?.takeIf { it in 0L..CORRELATION_MS }
        } else null
        val evidence = !used && adjacent && previousPosition == position && buffering && !playing && !loading &&
            suspectStop && fresh!!.allocatedBytes in 0 until TARGET_BYTES &&
            transport?.bodyActive == true && transport.pendingReads == 0 && transport.openGapMs >= 2_000L
        if (evidence) {
            consecutive = (consecutive + 1).coerceAtMost(3)
            if (lastDecisionAt != fresh!!.atMs) distinctDecisions = (distinctDecisions + 1).coerceAtMost(2)
            lastDecisionAt = fresh.atMs
        } else {
            consecutive = 0
            distinctDecisions = 0
            lastDecisionAt = null
        }
        previousAt = now
        previousPosition = position
        wasBuffering = buffering
        return Sample(correlation, consecutive >= 3 && distinctDecisions >= 2)
    }

    companion object {
        const val CORRELATION_MS = 30_000L
        private const val TARGET_BYTES = 24 * 1024 * 1024
    }
}

/** A manifest alone is not playable media. Require real output and a live manifest for HLS learning. */
internal object LiveFormatReliability {
    fun canLearn(format: LiveStreamFormatHint, hls: HlsLiveEdgeDetail): Boolean = when (format) {
        LiveStreamFormatHint.TS -> true
        LiveStreamFormatHint.HLS -> hls.confirmed && hls.live && hls.mediaLoads > 0
        else -> false
    }

    /** Invalidate an existing matching alternative preference; never use access denial to retry/switch. */
    fun invalidatesAlternative(original: LiveStreamFormatHint, current: LiveStreamFormatHint,
        httpStatus: Int?): Boolean = original.isSwitchable() && current.isSwitchable() &&
        current != original && httpStatus in setOf(401, 403)
}