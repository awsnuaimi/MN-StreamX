package mnstudio.apps.mnstreamx.domain.performance

/** A conservative diagnostic plausibility bound, NOT a media-time correction or hard buffer limit. */
internal object LiveTimelineIntegrity {
    const val PLAUSIBILITY_LIMIT_MS = 120_000L
    fun plausible(bufferMs: Long) = bufferMs in 0L..PLAUSIBILITY_LIMIT_MS
    fun suspicious(bufferMs: Long) = bufferMs > PLAUSIBILITY_LIMIT_MS
}

enum class LiveWatchdogBlocker {
    QUALIFIED, FORMAT, NOT_BUFFERING, NOT_LOADING, BUFFER, NO_LOAD_SAMPLE, STALE_LOAD_SAMPLE,
    LOAD_STOPPED, ALLOCATION, LOAD_BUFFER, NO_TRANSPORT, NO_BODY, READ_COUNT, READ_AGE, DATA_GAP,
    NOT_QUALIFIED, NOT_ACTIVE, PERMISSION, NOT_ESTABLISHED, RECOVERY_PHASE, NO_TIMER,
    RETRY_PENDING, NETWORK, NO_STALL_CLOCK, SERVER_WAIT, STALL_AGE, DEADLINE, EARLY_REQUESTED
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
        return blocker(format, buffering, loading, bufferMs, nowMs, load, transport) == LiveWatchdogBlocker.QUALIFIED
    }

    fun blocker(format: LiveStreamFormatHint, buffering: Boolean, loading: Boolean,
        bufferMs: Long, nowMs: Long, load: LiveLoadObservation?, transport: LiveTransportDetail?): LiveWatchdogBlocker {
        return when {
            format != LiveStreamFormatHint.TS -> LiveWatchdogBlocker.FORMAT
            !buffering -> LiveWatchdogBlocker.NOT_BUFFERING
            !loading -> LiveWatchdogBlocker.NOT_LOADING
            bufferMs !in 0L..1_000L -> LiveWatchdogBlocker.BUFFER
            load == null -> LiveWatchdogBlocker.NO_LOAD_SAMPLE
            transport == null -> LiveWatchdogBlocker.NO_TRANSPORT
            nowMs - load.atMs !in 0L..2_500L -> LiveWatchdogBlocker.STALE_LOAD_SAMPLE
            !load.shouldLoad -> LiveWatchdogBlocker.LOAD_STOPPED
            load.allocatedBytes !in 0 until TARGET_BYTES -> LiveWatchdogBlocker.ALLOCATION
            load.bufferedMs?.let { it in 0L..2_000L } != true -> LiveWatchdogBlocker.LOAD_BUFFER
            !transport.bodyActive -> LiveWatchdogBlocker.NO_BODY
            transport.pendingReads != 1 -> LiveWatchdogBlocker.READ_COUNT
            transport.pendingReadMs < MIN_PENDING_READ_MS -> LiveWatchdogBlocker.READ_AGE
            transport.openGapMs < MIN_PENDING_READ_MS -> LiveWatchdogBlocker.DATA_GAP
            else -> LiveWatchdogBlocker.QUALIFIED
        }
    }
}