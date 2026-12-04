package mnstudio.apps.mnstreamx.data.caption.root

/** Sample current-process PSS at most every 100ms, except explicit checkpoints.
 * Callers serialize access. Samples are not an instantaneous native high-water mark. */
internal class RootPssSampler(private val now: () -> Long, private val read: () -> Long) {
    data class Sample(val kiB: Long, val ageMillis: Long, val peakKiB: Long,
        val probes: Long, val probeMillis: Long)
    private var at: Long? = null
    private var value = 0L
    private var peak = 0L
    private var probes = 0L
    private var probeMillis = 0L

    fun sample(force: Boolean = false): Sample {
        val began = now()
        val previous = at
        if (force || previous == null || began < previous || began - previous >= 100) {
            value = read()
            val ended = now()
            probeMillis += (ended - began).coerceAtLeast(0)
            probes++
            peak = maxOf(peak, value)
            at = ended
        }
        return Sample(value, (now() - checkNotNull(at)).coerceAtLeast(0), peak, probes, probeMillis)
    }
}