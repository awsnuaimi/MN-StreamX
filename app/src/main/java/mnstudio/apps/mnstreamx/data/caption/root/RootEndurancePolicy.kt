package mnstudio.apps.mnstreamx.data.caption.root

/** Lab only: no mode is a resident-live activation credential. */
internal object RootEndurancePolicy {
    data class Plan(val mode: String, val seconds: Int, val paced: Boolean, val natural: Boolean = false, val abortAtMs: Long? = null) {
        val deadlineMillis: Long get() = seconds * 2_000L + 60_000L
    }
    val plans = listOf(Plan("endurance-fast-60", 60, false), Plan("endurance-fast-180", 180, false),
        Plan("endurance-fast-300", 300, false), Plan("endurance-paced-60", 60, true),
        Plan("endurance-paced-300", 300, true), Plan("endurance-natural-wav", 300, true, true),
        Plan("endurance-abort-60", 60, false, abortAtMs = 12_000))
    fun plan(mode: String): Plan? = plans.firstOrNull { it.mode == mode }
    fun deadlineMillis(mode: String): Long = plan(mode)?.deadlineMillis ?: 180_000L
    fun watchdogMillis(mode: String): Long = plan(mode)?.let { it.deadlineMillis + 30_000L } ?: 240_000L
    // Observed ~55–60 MiB growth from pre-utterance RSS in the short trials.
    // 48 + existing 16 MiB overlap reserve = 64 MiB projected growth.
    const val MT_RESERVE_MIB = 48L
    const val QUEUE_CAPACITY = 2
    const val CHUNK_SAMPLES = 1600
    const val MAX_METRIC_SAMPLES = 3001
    const val MIN_WAV_SAMPLES = 60 * 16000L
    const val MAX_WAV_SAMPLES = 300 * 16000L
    fun releaseMillis(endUs: Long): Long = (endUs + 999L) / 1000L
}

/** Conservative per-job growth estimate, increased only by measured RSS/new HWM. */
internal class RootEnduranceProjection {
    private var base: Long? = null
    private var initialHwm = 0L
    private var peak = 0L
    var maxGrowthKiB = 0L; private set
    var completedJobs = 0; private set
    fun extraMiB(): Long = maxOf(RootEndurancePolicy.MT_RESERVE_MIB,
        (maxGrowthKiB + 1023) / 1024 + 8 - 16).coerceAtMost(256)
    fun begin(rss: Long, hwm: Long) { base = rss; initialHwm = hwm; peak = rss }
    fun sample(rss: Long, hwm: Long) {
        if (base == null) return
        peak = maxOf(peak, rss, if (hwm > initialHwm) hwm else rss)
    }
    fun finish() {
        val started = base ?: return
        maxGrowthKiB = maxOf(maxGrowthKiB, (peak - started).coerceAtLeast(0))
        completedJobs++; base = null
    }
}

/** As with Kotlin use(), preserve the original failure and never report a failed close as successful. */
internal fun <T : AutoCloseable, R> T.enduranceUse(closed: () -> Unit, block: (T) -> R): R {
    var failure: Throwable? = null
    try { return block(this) }
    catch (e: Throwable) { failure = e; throw e }
    finally {
        try { close(); closed() }
        catch (e: Throwable) { if (failure != null) failure.addSuppressed(e) else throw e }
    }
}
