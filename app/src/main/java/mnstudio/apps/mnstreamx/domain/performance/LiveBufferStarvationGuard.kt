package mnstudio.apps.mnstreamx.domain.performance

/** TS only: a full allocator is not proof of starvation. Require consecutive fresh,
 * same-attempt samples of a stopped loader, low playable buffer and no pending read.
 * Does not change loading limits or rewrite media timestamps. */
internal class LiveBufferStarvationGuard {
    private var lastAt: Long? = null
    private var lastPosition: Long? = null
    private var lastDecision: Long? = null
    private var consecutive = 0
    private var decisions = 0
    private var used = false

    fun reset() {
        lastAt = null; lastPosition = null; lastDecision = null
        consecutive = 0; decisions = 0
    }

    fun accepted() { used = true; reset() }

    fun sample(now: Long, format: LiveStreamFormatHint, allowed: Boolean, established: Boolean,
        position: Long, bufferMs: Long, buffering: Boolean, playing: Boolean, loading: Boolean,
        load: LiveLoadObservation?, transport: LiveTransportDetail?): Boolean {
        val valid = !used && format == LiveStreamFormatHint.TS && allowed && established && position >= 0L &&
            buffering && !playing && !loading && bufferMs in 0L..1_000L && load != null &&
            now - load.atMs in 0L..2_500L && !load.shouldLoad && load.allocatedBytes >= TARGET_BYTES &&
            load.bufferedMs?.let { it in 0L..2_000L } == true && transport?.bodyActive == true &&
            transport.pendingReads == 0 && transport.openGapMs >= 2_000L
        if (!valid) { reset(); return false }
        if (lastAt?.let { now - it in 1L..2_500L } != true || lastPosition != position) reset()
        consecutive = (consecutive + 1).coerceAtMost(3)
        if (lastDecision != load!!.atMs) decisions = (decisions + 1).coerceAtMost(2)
        lastDecision = load.atMs; lastAt = now; lastPosition = position
        return consecutive >= 3 && decisions >= 2
    }

    companion object {
        const val TARGET_BYTES = 24 * 1024 * 1024

    }
}

/** Snapshot counters only, shared by successive attempts of one selection. Callback-time
 * bytes are in-use allocations, not proof of retained heap or a leak. */
data class LiveAllocatorLifecycleSnapshot(val starts: Int = 0, val firstLoadLastBytes: Int? = null,
    val firstLoadMaxBytes: Int? = null, val resets: Int = 0, val beforeLastBytes: Int? = null,
    val afterLastBytes: Int? = null, val afterMaxBytes: Int? = null, val afterNonzero: Int = 0)

internal class LiveAllocatorLifecycle {
    private var value = LiveAllocatorLifecycleSnapshot()
    @Synchronized fun firstLoad(bytes: Int) {
        if (bytes < 0) return
        value = value.copy(starts = inc(value.starts), firstLoadLastBytes = bytes,
            firstLoadMaxBytes = maxOf(value.firstLoadMaxBytes ?: bytes, bytes))
    }
    @Synchronized fun reset(before: Int, after: Int) {
        if (before < 0 || after < 0) return
        value = value.copy(resets = inc(value.resets), beforeLastBytes = before, afterLastBytes = after,
            afterMaxBytes = maxOf(value.afterMaxBytes ?: after, after),
            afterNonzero = if (after > 0) inc(value.afterNonzero) else value.afterNonzero)
    }
    @Synchronized fun snapshot() = value
    private fun inc(n: Int) = (n + 1).coerceAtMost(1_000_000)
}
