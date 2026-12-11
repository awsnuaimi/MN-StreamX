package mnstudio.apps.mnstreamx.data.caption.root

import java.util.Collections
import java.util.IdentityHashMap
import mnstudio.apps.mnstreamx.data.caption.direct.DirectTranslationRejected
import mnstudio.apps.mnstreamx.data.caption.direct.DirectEngineFailure

/** Preserve an allowlisted worker failure through Future/Completion wrappers.
 * Unrecognized exception messages are never included in the exported report. */
internal object RootLabFailure {
    private const val MAX_CAUSES = 8
    private val allowed = setOf("rss-limit", "projected-rss", "pss-limit", "projected-pss", "system-memory", "invalid-memory", "deadline", "cancelled",
        "guard-stopped", "translation-worker-stopped", "prepare-root-store-first", "install-polish-voice-first",
        "page-eviction-unavailable", "initializer-copy-refused", "run-controls-first", "control-output-mismatch",
        "stop-captions-before-testing", "unsupported-thread-count", "insufficient-storage", "speech-empty", "translation-all-rejected",
        "translation-outcome-duplicate", "translation-outcome-missing", "translation-rejection-unknown",
        "fixture-replay-empty", "fixture-replay-input-limit", "fixture-replay-invalid", "fixture-replay-ambiguous",
        "fixture-replay-incomplete", "endurance-wav-format", "endurance-wav-duration",
        "endurance-test-abort", "endurance-wav-truncated", "endurance-wav-unavailable", "endurance-metric-limit",
        "translation-output-invalid", "translation-output-index", "invalid-resident-lease", "wrong-lease-owner", "inference-still-active")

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
            if (cause is DirectTranslationRejected) known = cause.reportCode
            if (cause is DirectEngineFailure) known = cause.fault.code
            current = cause.cause
        }
        return known ?: type
    }
}
