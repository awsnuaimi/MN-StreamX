package mnstudio.apps.mnstreamx.data.caption.root

import org.json.JSONArray
import org.json.JSONObject

/** Bounded measurements, separate from recognition correctness and video display latency. */
internal class RootEnduranceMetrics(private val paced: Boolean) {
    data class Distribution(val count: Int, val p50: Long?, val p95: Long?, val max: Long?)
    /** PCM time is relative to the fixture. The other two instants share the elapsedRealtime clock. */
    data class Stages(val consumedUs: Long, val dequeuedAt: Long, val translationAt: Long,
        val mtChecksMs: Long)
    data class SlowResult(val attempt: Int, val mediaEndMs: Long, val tailMs: Long, val inputLagMs: Long,
        val queueMs: Long, val admissionMs: Long, val translationMs: Long, val mtChecksMs: Long, val totalMs: Long)
    data class Snapshot(val offered: Int, val completed: Int, val dropped: Int, val queuePeak: Int,
        val queueAge: Distribution, val endpointLatency: Distribution, val mediaEndLatency: Distribution,
        val inputLag: Distribution, val mediaToEndpoint: Distribution, val aboveLimit: Int,
        val unmatched: Int, val slowest: List<SlowResult>)
    private val queueAge = ArrayList<Long>()
    private val endpointLatency = ArrayList<Long>()
    private val mediaEndLatency = ArrayList<Long>()
    private val inputLag = ArrayList<Long>()
    private val mediaToEndpoint = ArrayList<Long>()
    private val slowest = ArrayList<SlowResult>(SLOWEST_COUNT + 1)
    private var aboveLimit = 0
    private var unmatched = 0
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
    @Synchronized fun finish(ready: Long, now: Long, endUs: Long, audioStart: Long, accepted: Boolean,
        stages: Stages? = null) {
        completed++
        if (!accepted) return
        add(endpointLatency, now - ready)
        if (!paced) return

        val end = RootEndurancePolicy.releaseMillis(endUs)
        val total = now - audioStart - end
        // Every accepted result still contributes to the gate, even with incomplete diagnostics.
        add(mediaEndLatency, total)
        add(mediaToEndpoint, ready - audioStart - end)
        if (total > LiveAudioValidationPolicy.MEDIA_P95_LIMIT_MS) aboveLimit++
        if (stages == null || endUs < 0 || stages.consumedUs < endUs || stages.dequeuedAt < ready ||
            stages.translationAt < stages.dequeuedAt || now < stages.translationAt) {
            unmatched++
            return
        }
        val consumed = RootEndurancePolicy.releaseMillis(stages.consumedUs)
        val lag = ready - audioStart - consumed
        if (lag < 0) { unmatched++; return }
        val row = SlowResult(completed, end, consumed - end, lag, stages.dequeuedAt - ready,
            stages.translationAt - stages.dequeuedAt, now - stages.translationAt, stages.mtChecksMs, total)
        // Stable ordering for ties. Never keep text, PCM, or an unlimited list of observations.
        val before = slowest.indexOfFirst { it.totalMs < total }
        slowest.add(if (before < 0) slowest.size else before, row)
        if (slowest.size > SLOWEST_COUNT) slowest.removeAt(SLOWEST_COUNT)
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
        distribution(queueAge), distribution(endpointLatency), distribution(mediaEndLatency), distribution(inputLag),
        distribution(mediaToEndpoint), aboveLimit, unmatched, slowest.toList())

    companion object { const val SLOWEST_COUNT = 6 }
}

/** Serialize only after joining the worker. Do not mix percentiles from different utterances. */
internal fun RootEnduranceMetrics.Snapshot.toReport(): JSONObject {
    fun distribution(d: RootEnduranceMetrics.Distribution) = JSONObject().put("n", d.count)
        .put("p50_ms", d.p50 ?: JSONObject.NULL).put("p95_ms", d.p95 ?: JSONObject.NULL)
        .put("max_ms", d.max ?: JSONObject.NULL)
    val metrics = JSONObject().put("offered", offered).put("completed", completed).put("queue_drops", dropped)
        .put("sampled_queue_peak", queuePeak).put("queue_capacity", RootEndurancePolicy.QUEUE_CAPACITY)
        .put("queue_age", distribution(queueAge)).put("endpoint_to_result", distribution(endpointLatency))
        .put("media_end_to_result", distribution(mediaEndLatency)).put("input_lag", distribution(inputLag))
    val p95 = mediaEndLatency.p95 ?: return metrics
    val limit = LiveAudioValidationPolicy.MEDIA_P95_LIMIT_MS
    val details = JSONArray()
    for (row in slowest) details.put(JSONObject().put("attempt", row.attempt)
        .put("media_end_ms", row.mediaEndMs).put("audio_tail_ms", row.tailMs)
        .put("input_lag_at_endpoint_ms", row.inputLagMs).put("queue_ms", row.queueMs)
        .put("admission_ms", row.admissionMs).put("translation_ms", row.translationMs)
        .put("mt_checks_included_ms", row.mtChecksMs).put("total_ms", row.totalMs))
    return metrics.put("media_end_to_endpoint", distribution(mediaToEndpoint))
        .put("latency_breakdown", JSONObject().put("p95_limit_ms", limit).put("p95_within_limit", p95 <= limit)
            .put("over_limit", aboveLimit).put("unmatched", unmatched).put("slowest", details))
}
