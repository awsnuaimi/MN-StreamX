package mnstudio.apps.mnstreamx.domain.caption

/** Experimental bounded group sizes; compare full groups, never wait for audio.
 * The speech and translation engines still run serially. */
internal class DirectGroupPolicy {
    companion object {
        const val BASE_WINDOWS = 3
        const val MAX_WINDOWS = 6
        const val MAX_SAMPLES = 192_000
    }
    private var selected = BASE_WINDOWS
    private var previous = BASE_WINDOWS
    private var baseline = 0.0
    private var sumRate = 0.0
    private var count = 0
    private var cooldown = 0
    private var limited = 0
    private var lastWall = 16_000L
    private var lastAudio = 6_000L
    // Phase 10 device profile: about 4.5s in Vosk load/create/release.
    // Replace the initial estimate with observed setup costs (not decoder time).
    private var fixedMillis = 4_500L
    private var trialBaseline = 0.0
    val windows get() = selected
    fun prediction(audioMs: Long): Long {
        // Setup is paid once per group. Only the remaining cost scales with audio.
        // Treat all unmeasured cost (including translation) as variable, conservatively.
        val fixed = fixedMillis.coerceIn(0L, lastWall / 2)
        val variable = (lastWall - fixed) * audioMs.coerceIn(0L, 12_000L) / lastAudio
        return (fixed + variable).coerceIn(4_000L, 36_000L)
    }
    private fun backoff() {
        selected = if (selected != previous) previous else if (selected == 6) 4 else BASE_WINDOWS
        previous = selected
        baseline = 0.0; trialBaseline = 0.0; count = 0; sumRate = 0.0; cooldown = 6; limited = 0
    }
    fun admissionLimited() {
        if (selected > BASE_WINDOWS && ++limited >= 2) backoff()
    }
    fun observe(audioMs: Long, elapsedMs: Long, full: Boolean, useful: Boolean, setupMs: Long? = null) {
        if (audioMs <= 0 || elapsedMs <= 0) return
        if (!full) return
        limited = 0
        lastWall = elapsedMs.coerceIn(4_000L, 36_000L)
        lastAudio = audioMs
        if (setupMs != null && setupMs > 0) {
            fixedMillis = (fixedMillis * 3 + setupMs.coerceIn(0L, lastWall / 2)) / 4
        }
        if (!useful || elapsedMs >= 28_000L) {
            backoff()
            return
        }
        if (cooldown > 0) { cooldown--; return }
        sumRate += audioMs.toDouble() / elapsedMs
        if (++count < 3) return
        val rate = sumRate / count
        count = 0; sumRate = 0.0
        if (selected != previous && rate < trialBaseline * 1.08) {
            backoff()
            return
        }
        baseline = rate
        previous = selected
        val next = if (selected == 3) 4 else if (selected == 4) 6 else 6
        // Leave headroom for the oldest window and the existing 36s hard bound.
        if (next != selected && prediction(next * 2_000L) <= 26_000L) {
            trialBaseline = baseline
            selected = next
        }
    }
}