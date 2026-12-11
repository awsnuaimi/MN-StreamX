package mnstudio.apps.mnstreamx.data.caption.root

import mnstudio.apps.mnstreamx.data.caption.direct.DirectHybridPolicy
import mnstudio.apps.mnstreamx.data.caption.direct.DirectLabPolicy

/** Explicit experiment limits. PSS is proportional accounting, not saved memory.
 * The budgeted trial raises RSS admission and independently bounds sampled PSS.
 * Only the lab and explicitly enabled resident live trial use BUDGETED. */
internal object RootLabMemoryProfile {
    const val BUDGETED_MODE = "continuous-budgeted"
    enum class Limits(val rssKiB: Long, val pssKiB: Long?) {
        STANDARD(384 * 1024L, null),
        BUDGETED(448 * 1024L, 352 * 1024L),
        LIVE_VALIDATION(LiveAudioValidationPolicy.RSS_LIMIT_KIB, LiveAudioValidationPolicy.PSS_LIMIT_KIB)
    }
    fun forMode(mode: String): Limits =
        if (mode in setOf(BUDGETED_MODE, RootLabThreadPolicy.CONTINUOUS_MODE, RootLabProbePolicy.MODE,
                RootLabReplayPolicy.MODE)) Limits.BUDGETED
        else Limits.STANDARD

    fun refusal(limits: Limits, memory: DirectHybridPolicy.Memory, pssKiB: Long?,
        extraMiB: Long = 0, projected: Boolean = false): String? {
        if (limits == Limits.STANDARD) return DirectHybridPolicy.refusal(memory, extraMiB, projected)
        require(extraMiB in 0..256)
        if (memory.rssKiB <= 0 || memory.hwmKiB < memory.rssKiB || pssKiB == null || pssKiB <= 0)
            return "invalid-memory"
        if (memory.rssKiB > limits.rssKiB || memory.hwmKiB > limits.rssKiB) return "rss-limit"
        if (!DirectLabPolicy.admitted(memory.availableBytes, memory.thresholdBytes, memory.low, extraMiB))
            return "system-memory"
        val pssLimit = checkNotNull(limits.pssKiB)
        if (pssKiB > pssLimit) return "pss-limit"
        if (projected) {
            val reserveKiB = (extraMiB + DirectHybridPolicy.OVERLAP_RESERVE_MIB) * 1024
            if (memory.rssKiB + reserveKiB > limits.rssKiB) return "projected-rss"
            if (pssKiB + reserveKiB > pssLimit) return "projected-pss"
        }
        return null
    }
}
