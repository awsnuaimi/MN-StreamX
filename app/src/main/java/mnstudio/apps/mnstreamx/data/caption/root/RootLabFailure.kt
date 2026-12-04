package mnstudio.apps.mnstreamx.data.caption.root

import java.util.Collections
import java.util.IdentityHashMap

/** Preserve an allowlisted worker failure through Future/Completion wrappers.
 * Unrecognized exception messages are never included in the exported report. */
internal object RootLabFailure {
    private const val MAX_CAUSES = 8
    private val allowed = setOf("rss-limit", "projected-rss", "pss-limit", "projected-pss", "system-memory", "invalid-memory", "deadline", "cancelled",
        "guard-stopped", "translation-worker-stopped", "prepare-root-store-first", "install-polish-voice-first",
        "page-eviction-unavailable", "initializer-copy-refused", "run-controls-first", "control-output-mismatch",
        "stop-captions-before-testing", "insufficient-storage")

    fun reason(error: Throwable): String {
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = error
        var known: String? = null
        var type = "Throwable"
        repeat(MAX_CAUSES) {
            val cause = current ?: return known ?: type
            if (!seen.add(cause)) return known ?: type
            type = cause.javaClass.simpleName.ifBlank { "Throwable" }
            cause.message?.takeIf { it in allowed }?.let { known = it }
            current = cause.cause
        }
        return known ?: type
    }
}