package mnstudio.apps.mnstreamx.domain.performance

/** A conservative diagnostic plausibility bound, NOT a media-time correction or hard buffer limit. */
internal object LiveTimelineIntegrity {
    const val PLAUSIBILITY_LIMIT_MS = 120_000L
    fun plausible(bufferMs: Long) = bufferMs in 0L..PLAUSIBILITY_LIMIT_MS
    fun suspicious(bufferMs: Long) = bufferMs > PLAUSIBILITY_LIMIT_MS
}

/** A bounded fast-watchdog candidate. A callback gap alone is never sufficient.
 * TS only (URL hint); require a real outstanding read and a fresh positive load decision.
 * Unknown/stale measurements keep the original watchdog. The controller also checks
 * permission, network, recovery phase, server cooldown and elapsed stall time. */
internal object LiveReadStallPolicy {
    const val MIN_PENDING_READ_MS = 8_000L
    const val MIN_STALL_MS = 10_000L
    private const val TARGET_BYTES = 24 * 1024 * 1024

    fun qualifies(format: LiveStreamFormatHint, buffering: Boolean, loading: Boolean,
        bufferMs: Long, nowMs: Long, load: LiveLoadObservation?, transport: LiveTransportDetail?): Boolean {
        if (format != LiveStreamFormatHint.TS || !buffering || !loading || bufferMs !in 0L..1_000L) return false
        val decision = load ?: return false
        val read = transport ?: return false
        return nowMs - decision.atMs in 0L..2_500L && decision.shouldLoad &&
            decision.allocatedBytes in 0 until TARGET_BYTES &&
            decision.bufferedMs?.let { it in 0L..2_000L } == true &&
            read.bodyActive && read.pendingReads == 1 && read.pendingReadMs >= MIN_PENDING_READ_MS &&
            read.openGapMs >= MIN_PENDING_READ_MS
    }
}