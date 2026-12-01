package mnstudio.apps.mnstreamx.domain.caption

/** Adaptive live windows for native and translation deadlines; never replay stale audio. */
class CaptionWindowRecovery(initialWindowMillis: Int = 5000,
    private val minimumWindowMillis: Int = 2500,
    private val keepListeningOnDeadline: Boolean = false) {
    init {
        require(minimumWindowMillis in MIN_CAPTURE_MILLIS..2500)
        require(initialWindowMillis in minimumWindowMillis..5000)
    }
    var windowMillis = initialWindowMillis
        private set
    private var consecutiveFailures = 0
    val retryDelayMillis: Long get() = if (keepListeningOnDeadline && consecutiveFailures >= 3)
        maxOf(2000L, minimumWindowMillis.toLong()) else 0L
    fun retry(): Boolean {
        consecutiveFailures = (consecutiveFailures + 1).coerceAtMost(3)
        if (consecutiveFailures >= 3 && !keepListeningOnDeadline) return false
        adaptThroughput()
        return true
    }
    /** Shrink only while the audio capture path supports a smaller window. */
    fun adaptThroughput(): Boolean {
        if (windowMillis <= minimumWindowMillis) return false
        windowMillis = when {
            windowMillis > 3500 -> 3500
            windowMillis > 2500 -> 2500
            else -> minimumWindowMillis
        }
        return true
    }
    fun succeeded() { consecutiveFailures = 0 }
    fun accepts(window: AudioWindow) = window.durationMillis <= windowMillis

    companion object {
        const val MIN_CAPTURE_MILLIS = 1500
    }
}