package mnstudio.apps.mnstreamx.player.recovery

/** One special retry for the entire user selection, not per attempt or stable epoch.
 * Plain IllegalStateException only: codec-specific subclasses and wrapped failures
 * (including access, TLS and memory errors) remain terminal. */
internal class LiveRuntimeRetryBudget {
    private var used = false
    fun claim(code: Int, unexpectedPlayerError: Boolean, cause: Throwable?, established: Boolean,
        allowed: Boolean, validated: Boolean, reconnect: Boolean, idleRecovery: Boolean,
        httpStatus: Int?): Boolean {
        if (used || code != 1004 || !unexpectedPlayerError || !established || !allowed ||
            !validated || !reconnect || !idleRecovery || httpStatus != null ||
            cause == null || cause.javaClass != IllegalStateException::class.java || cause.cause != null) return false
        used = true
        return true
    }
    fun reset() { used = false }
}
