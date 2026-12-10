package mnstudio.apps.mnstreamx.domain.caption

/** Session-local cost estimates for the serial Vosk/ONNX route. Never relax memory
 * or cue-age limits. A slow single input is evidence against a large text batch. */
internal class DirectAdaptiveBudget {
    private var fixedMs = 0L
    private var decodeMsPerSecond = 0L
    private var singleTextMs = 0L
    private var limited = false

    val textReserveMillis: Long get() = singleTextMs.coerceAtMost(12_000L)
    val textLimit: Int get() = when {
        !limited -> 3
        singleTextMs == 0L -> 1
        else -> (12_000L / singleTextMs).toInt().coerceIn(1, 3)
    }

    fun observe(audioMs: Long, decodeMs: Long, speechMs: Long, textMs: Long,
        inputs: Int, completed: Boolean) {
        if (audioMs !in 1..12_000L || decodeMs !in 1..120_000L ||
            speechMs !in decodeMs..120_000L || inputs !in 1..6 || textMs !in 1..120_000L) return
        fixedMs = smooth(fixedMs, speechMs - decodeMs)
        decodeMsPerSecond = smooth(decodeMsPerSecond, (decodeMs * 1000 / audioMs).coerceAtLeast(1))
        if (inputs == 1 && completed) {
            singleTextMs = smooth(singleTextMs, textMs.coerceIn(1_000L, 12_000L))
            limited = singleTextMs > 4_000L
        } else if (!completed) {
            // A batch deadline gives no reliable per-input timing. Use one input
            // on the next cycle, then learn from a successful single result.
            singleTextMs = maxOf(singleTextMs, 6_001L)
            limited = true
        }
    }

    private fun smooth(old: Long, sample: Long): Long = if (old == 0L) sample else (old * 3 + sample) / 4

    fun forecast(audioMs: Long, fallbackMs: Long): Long {
        if (!limited || decodeMsPerSecond == 0L) return fallbackMs
        return (fixedMs + decodeMsPerSecond * audioMs.coerceIn(0, 12_000L) / 1000 +
            maxOf(singleTextMs, 4_000L)).coerceIn(4_000L, 36_000L)
    }

    /** Keep the newest feasible suffix; never discard additional audio just to
     * fill a larger group. Keep one window as a probe if no suffix fits. The
     * scheduler's independent hard admission check still applies to that probe. */
    fun <T> fitSpeech(group: List<T>, duration: (T) -> Long, fits: (T, Long) -> Boolean): List<T> {
        if (!limited) return group
        var first = 0
        while (first < group.lastIndex) {
            val suffix = group.subList(first, group.size)
            if (fits(suffix.first(), forecast(suffix.sumOf(duration), 16_000L))) break
            first++
        }
        return group.drop(first)
    }

    /** Cached values are free. Keep recent uncached utterances, preserving their
     * original order and individual boundaries; never merge or truncate text. */
    fun <T> fitText(items: List<T>, cached: (T) -> Boolean): List<T> {
        if (!limited) return items
        var left = textLimit
        return items.asReversed().filter {
            if (cached(it)) true else if (left > 0) { left--; true } else false
        }.asReversed()
    }
}
