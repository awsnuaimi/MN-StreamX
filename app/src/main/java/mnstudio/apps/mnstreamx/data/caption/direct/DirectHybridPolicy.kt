package mnstudio.apps.mnstreamx.data.caption.direct

/** The overlap experiment never increases the production limit. Estimates are
 * admission reserves, not guaranteed maximum native allocations. */
internal object DirectHybridPolicy {
    const val RSS_LIMIT_KIB = 384 * 1024L
    const val OVERLAP_RESERVE_MIB = 16L
    const val VOSK_RESERVE_MIB = 160L
    const val ONNX_RESERVE_MIB = 192L
    const val MODE_TIMEOUT_MS = 45_000L
    data class Memory(val rssKiB: Long, val hwmKiB: Long, val availableBytes: Long,
        val thresholdBytes: Long, val low: Boolean)

    fun refusal(memory: Memory, extraMiB: Long = 0, projected: Boolean = false): String? {
        require(extraMiB in 0..256)
        if (memory.rssKiB <= 0 || memory.hwmKiB < memory.rssKiB) return "invalid-memory"
        if (memory.rssKiB > RSS_LIMIT_KIB || memory.hwmKiB > RSS_LIMIT_KIB) return "rss-limit"
        if (!DirectLabPolicy.admitted(memory.availableBytes, memory.thresholdBytes, memory.low, extraMiB))
            return "system-memory"
        if (projected && memory.rssKiB + (extraMiB + OVERLAP_RESERVE_MIB) * 1024 > RSS_LIMIT_KIB)
            return "projected-rss"
        return null
    }

    fun overlapMs(aStart: Long, aEnd: Long, bStart: Long, bEnd: Long): Long =
        (minOf(aEnd, bEnd) - maxOf(aStart, bStart)).coerceAtLeast(0L)
}