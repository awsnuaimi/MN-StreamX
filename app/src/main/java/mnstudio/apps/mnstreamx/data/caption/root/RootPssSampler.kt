package mnstudio.apps.mnstreamx.data.caption.root

/** Bound routine PSS sampling; explicit checkpoints always bypass the interval.
 * Callers serialize access. Samples are not an instantaneous native high-water mark. */
internal class RootPssSampler(private val now: () -> Long, private val read: () -> Long,
    val intervalMillis: Long = 100L) {
    data class Sample(val kiB: Long, val ageMillis: Long, val peakKiB: Long,
        val probes: Long, val probeMillis: Long, val forcedProbes: Long)
    init { require(intervalMillis in 100..1000) }
    private var at: Long? = null
    private var value = 0L
    private var peak = 0L
    private var probes = 0L
    private var probeMillis = 0L
    private var forcedProbes = 0L

    fun sample(force: Boolean = false): Sample {
        val began = now()
        val previous = at
        if (force || previous == null || began < previous || began - previous >= intervalMillis) {
            value = read()
            val ended = now()
            probeMillis += (ended - began).coerceAtLeast(0)
            probes++
            if (force) forcedProbes++
            peak = maxOf(peak, value)
            at = ended
        }
        return Sample(value, (now() - checkNotNull(at)).coerceAtLeast(0), peak, probes, probeMillis, forcedProbes)
    }
    companion object {
        // RSS/system checks retain their own faster cadence. PSS is expensive on
        // low-power TVs; its periodic sampling has coarser temporal resolution.
        const val STEADY_INTERVAL_MS = 500L
    }
}