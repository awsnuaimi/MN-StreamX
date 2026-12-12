package mnstudio.apps.mnstreamx.data.caption.root

/** Opt-in test, not a production qualification. Keep the 384 MiB RSS limit. */
internal object LiveAudioValidationPolicy {
    const val DURATION_MS = 300_000L
    const val MEDIA_P95_LIMIT_MS = 4_000L
    const val ARM_TTL_MS = 600_000L
    const val THREADS = 2
    const val RSS_LIMIT_KIB = 384 * 1024L
    const val PSS_LIMIT_KIB = 352 * 1024L
    // Measured growth ~61 MiB; reserve 56 + 16 MiB overlap = 72 MiB.
    const val MT_RESERVE_MIB = 56L
    const val FAST = "endurance-fast-300"
    const val PACED = "endurance-paced-300"
    const val ABORT = "endurance-abort-60"

    data class Endurance(val audioMs: Long, val samples: Long, val offered: Long,
        val completed: Long, val attempts: Long, val accepted: Long, val rejected: Long,
        val drops: Long, val peakRss: Long, val hwm: Long, val rtf: Double,
        val minAvailable: Long, val probeFailures: Long, val inputComplete: Boolean,
        val ownersClosed: Boolean, val missingUs: Long, val discontinuities: Long,
        val modelLoads: Long, val queuePeak: Long, val queueCapacity: Long,
        val p95MediaAgeMs: Long?, val p95InputLagMs: Long?)

    fun qualifies(e: Endurance, paced: Boolean): Boolean =
        e.audioMs == DURATION_MS && e.samples == 4_800_000L && e.inputComplete && e.ownersClosed &&
            e.missingUs == 0L && e.discontinuities == 0L && e.modelLoads == 1L &&
            e.drops == 0L && e.queueCapacity == 2L && e.queuePeak in 0..2 &&
            e.offered == 50L && e.completed == e.offered && e.attempts == e.completed &&
            e.accepted in 48..50 && e.rejected == e.attempts - e.accepted &&
            memoryWithinLimit(e.peakRss, e.hwm) && e.minAvailable > 96 * 1024 * 1024L &&
            e.probeFailures == 0L && e.rtf.isFinite() && e.rtf > 0 &&
            if (paced) e.rtf <= 1.10 && e.p95MediaAgeMs != null && e.p95MediaAgeMs in 0L..MEDIA_P95_LIMIT_MS &&
                e.p95InputLagMs != null && e.p95InputLagMs in 0L..2_500L
            else e.rtf <= 0.8

    fun memoryWithinLimit(peak: Long, hwm: Long): Boolean = peak in 1..RSS_LIMIT_KIB && hwm in peak..RSS_LIMIT_KIB
    fun validArm(armedAt: Long, now: Long): Boolean = armedAt > 0 && now >= armedAt && now - armedAt < ARM_TTL_MS
}
