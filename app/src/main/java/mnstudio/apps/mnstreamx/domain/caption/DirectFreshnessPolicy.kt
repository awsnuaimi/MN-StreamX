package mnstudio.apps.mnstreamx.domain.caption

/** Prefer recent ready audio only after measured service time exceeds audio time.
 * This reduces queue age by explicitly discarding older queued windows; it does
 * not accelerate native inference or guarantee complete speech coverage. */
internal class DirectFreshnessPolicy {
    private var audioAverage = 0L
    private var wallAverage = 0L
    val overloaded get() = audioAverage > 0 && wallAverage > audioAverage

    fun observe(audioMs: Long, wallMs: Long) {
        if (audioMs !in 1..12_000L || wallMs !in 1..600_000L) return
        if (audioAverage == 0L) {
            audioAverage = audioMs
            wallAverage = wallMs
        } else {
            audioAverage = (audioAverage * 3 + audioMs) / 4
            wallAverage = (wallAverage * 3 + wallMs) / 4
        }
    }

    fun freshEnough(newest: AudioWindow, positionUs: Long): Boolean {
        if (!overloaded || positionUs == Long.MIN_VALUE || newest.startUs == Long.MIN_VALUE) return true
        // Convert before subtraction so even discontinuous clocks cannot overflow.
        val endMs = newest.startUs / 1000 + newest.durationMillis
        return positionUs / 1000 - endMs <= 2_000L
    }
}