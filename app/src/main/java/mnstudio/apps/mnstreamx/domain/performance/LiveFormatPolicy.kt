package mnstudio.apps.mnstreamx.domain.performance

enum class LiveFormatReason { ORIGINAL, LEARNED, CONTENT, SOURCE_ENDED, BEHIND_WINDOW, CAPABILITY_LOST, MANUAL }
enum class LiveFormatBlock { NONE, NO_PERMISSION, NETWORK, COOLDOWN, LIMIT, NON_ELIGIBLE, DISABLED }

/** Report contains enums/counts only; no route, credential or identity. Mixed selections are not S2 training data. */
data class LiveFormatDetail(
    val capabilities: LiveFormatCapabilities,
    val original: LiveStreamFormatHint,
    val initial: LiveStreamFormatHint,
    val current: LiveStreamFormatHint,
    val reason: LiveFormatReason,
    val switches: Int,
    val eligibleErrors: Int,
    val pending: LiveFormatReason?,
    val blocker: LiveFormatBlock,
    val learned: Boolean,
    val mixed: Boolean
)

internal class LiveFormatPolicy(
    private val original: LiveStreamFormatHint,
    capabilities: LiveFormatCapabilities,
    preferred: LiveStreamFormatHint?,
    private val manual: LiveStreamFormatHint? = null,
    private val fallbackEnabled: Boolean = true
) {
    private var caps = capabilities
    private val initial = (manual ?: preferred)?.takeIf { capabilities == LiveFormatCapabilities.BOTH &&
        original.isSwitchable() && it.isSwitchable() } ?: original
    var current = initial
        private set
    private var reason = when {
        manual != null && capabilities == LiveFormatCapabilities.BOTH && original.isSwitchable() && manual.isSwitchable() -> LiveFormatReason.MANUAL
        initial != original -> LiveFormatReason.LEARNED
        else -> LiveFormatReason.ORIGINAL
    }
    private var switches = 0
    private var trialLocked = false
    private var eligibleErrors = 0
    private var lastReason: LiveFormatReason? = null
    private var lastErrorAt: Long? = null
    private var count = 0
    private var pending: LiveFormatReason? = null
    private var blocker = if (manual != null && manual != original && initial != manual)
        LiveFormatBlock.NO_PERMISSION else LiveFormatBlock.NONE
    private var cleanSince: Long? = null
    private var lastProgress: Long? = null
    private var learned = false
    private var learnedAttempt = false
    private var mixed = false

    /** Called only by the existing scheduled retry (or a new start). Never starts a request itself. */
    fun prepare(capabilities: LiveFormatCapabilities, automatic: Boolean, validated: Boolean,
        claimSwitch: () -> Boolean): LiveStreamFormatHint {
        caps = capabilities
        if (current != original && caps != LiveFormatCapabilities.BOTH) {
            current = original; mixed = true; trialLocked = true
            resetErrors()
            reason = LiveFormatReason.CAPABILITY_LOST; blocker = LiveFormatBlock.NO_PERMISSION
            pending = null
        }
        val request = pending
        if (automatic && request != null) {
            blocker = when {
                !fallbackEnabled -> LiveFormatBlock.DISABLED
                caps != LiveFormatCapabilities.BOTH || !current.isSwitchable() -> LiveFormatBlock.NO_PERMISSION
                !validated -> LiveFormatBlock.NETWORK
                trialLocked -> LiveFormatBlock.LIMIT
                !claimSwitch() -> LiveFormatBlock.COOLDOWN
                else -> {
                    current = if (current == LiveStreamFormatHint.TS) LiveStreamFormatHint.HLS else LiveStreamFormatHint.TS
                    switches++; trialLocked = true; mixed = true; reason = request
                    resetErrors(); LiveFormatBlock.NONE
                }
            }
        }
        pending = null
        resetProgress()
        learnedAttempt = false
        return current
    }

    /** Return true when repeated format-specific failure warrants invalidating a remembered success.
     * Generic IO/timeouts, HTTP, permission loss and unvalidated connections are never switching evidence. */
    fun error(cause: LiveFormatReason?, retryable: Boolean, httpStatus: Int?, retryAfterMs: Long,
        validated: Boolean, allowed: Boolean, now: Long): Boolean {
        resetProgress()
        pending = null
        if (!retryable || httpStatus != null || retryAfterMs > 0 || !allowed || !validated ||
            !current.isSwitchable() || cause !in setOf(LiveFormatReason.CONTENT, LiveFormatReason.SOURCE_ENDED,
                LiveFormatReason.BEHIND_WINDOW) ||
            (cause == LiveFormatReason.BEHIND_WINDOW && current != LiveStreamFormatHint.HLS)) {
            resetErrors(); blocker = if (!validated) LiveFormatBlock.NETWORK else LiveFormatBlock.NON_ELIGIBLE
            return false
        }
        if (eligibleErrors < 1_000_000) eligibleErrors++
        val recent = lastErrorAt?.let { now - it in 0..ERROR_WINDOW_MS } == true
        count = if (recent && cause == lastReason) (count + 1).coerceAtMost(2) else 1
        lastReason = cause; lastErrorAt = now
        if (count < 2) return false
        blocker = when {
            !fallbackEnabled -> LiveFormatBlock.DISABLED
            caps != LiveFormatCapabilities.BOTH -> LiveFormatBlock.NO_PERMISSION
            trialLocked -> LiveFormatBlock.LIMIT
            else -> { pending = cause; LiveFormatBlock.NONE }
        }
        return true
    }

    /** Re-check freshly imported permission, including revocation, without touching an active stream. */
    fun updateCapabilities(value: LiveFormatCapabilities): Boolean {
        if (caps == value) return false
        caps = value
        if (caps != LiveFormatCapabilities.BOTH) { pending = null; blocker = LiveFormatBlock.NO_PERMISSION }
        return true
    }

    fun networkChanged() { resetProgress(); resetErrors(); pending = null }
    fun interrupted() { resetProgress() }
    fun permissionLost() { resetProgress(); resetErrors(); pending = null }

    /** Only contiguous, validated output progress earns a preference, once per attempt. */
    fun progress(now: Long, validated: Boolean): Boolean {
        if (!validated) { resetProgress(); return false }
        if (lastProgress?.let { now - it in 1..2_500L } != true) cleanSince = now
        lastProgress = now
        if (now - (cleanSince ?: now) < CLEAN_MS) return false
        // Keep recent failures inside the five-minute window, even after two clean minutes.
        if (lastErrorAt?.let { now - it !in 0..ERROR_WINDOW_MS } == true) resetErrors()
        if (manual != null || learnedAttempt || caps != LiveFormatCapabilities.BOTH || !current.isSwitchable()) return false
        learnedAttempt = true
        return true
    }
    fun memoryQueued(accepted: Boolean) { if (accepted) learned = true }
    fun snapshot() = LiveFormatDetail(caps, original, initial, current, reason, switches, eligibleErrors,
        pending, blocker, learned, mixed)
    private fun resetProgress() { cleanSince = null; lastProgress = null }
    private fun resetErrors() { lastReason = null; lastErrorAt = null; count = 0 }
    companion object {
        const val CLEAN_MS = 120_000L
        const val ERROR_WINDOW_MS = 300_000L
    }
}

internal fun LiveStreamFormatHint.isSwitchable() = this == LiveStreamFormatHint.TS || this == LiveStreamFormatHint.HLS