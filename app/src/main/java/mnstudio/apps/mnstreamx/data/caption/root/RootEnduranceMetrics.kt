package mnstudio.apps.mnstreamx.data.caption.root

/** Bounded measurements, separate from recognition correctness and video display latency. */
internal class RootEnduranceMetrics(private val paced: Boolean) {
    data class Distribution(val count: Int, val p50: Long?, val p95: Long?, val max: Long?)
    data class Snapshot(val offered: Int, val completed: Int, val dropped: Int, val queuePeak: Int,
        val queueAge: Distribution, val endpointLatency: Distribution, val mediaEndLatency: Distribution,
        val inputLag: Distribution)
    private val queueAge = ArrayList<Long>()
    private val endpointLatency = ArrayList<Long>()
    private val mediaEndLatency = ArrayList<Long>()
    private val inputLag = ArrayList<Long>()
    private var offered = 0; private var completed = 0; private var dropped = 0; private var queuePeak = 0
    private fun add(target: MutableList<Long>, value: Long) {
        check(target.size < RootEndurancePolicy.MAX_METRIC_SAMPLES) { "endurance-metric-limit" }
        target.add(value.coerceAtLeast(0))
    }
    @Synchronized fun offer(accepted: Boolean, depth: Int) {
        offered++; if (!accepted) dropped++
        queuePeak = maxOf(queuePeak, depth)
    }
    @Synchronized fun begin(ready: Long, now: Long) = add(queueAge, now - ready)
    @Synchronized fun finish(ready: Long, now: Long, endUs: Long, audioStart: Long, accepted: Boolean) {
        completed++
        if (accepted) {
            add(endpointLatency, now - ready)
            if (paced) add(mediaEndLatency, now - audioStart - RootEndurancePolicy.releaseMillis(endUs))
        }
    }
    @Synchronized fun chunk(now: Long, audioStart: Long, endUs: Long) {
        if (paced) add(inputLag, now - audioStart - RootEndurancePolicy.releaseMillis(endUs))
    }
    private fun distribution(values: List<Long>): Distribution {
        val sorted = values.sorted()
        fun percentile(p: Int) = if (sorted.isEmpty()) null else sorted[((sorted.size * p + 99) / 100 - 1).coerceAtLeast(0)]
        return Distribution(sorted.size, percentile(50), percentile(95), sorted.lastOrNull())
    }
    @Synchronized fun snapshot() = Snapshot(offered, completed, dropped, queuePeak,
        distribution(queueAge), distribution(endpointLatency), distribution(mediaEndLatency), distribution(inputLag))
}
