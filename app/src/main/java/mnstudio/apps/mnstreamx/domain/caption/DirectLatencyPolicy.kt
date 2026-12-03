package mnstudio.apps.mnstreamx.domain.caption

/** Media age and compute time are different clocks. Keep a hard latency bound
 * and use measured group costs to avoid starting work that cannot be useful. */
internal class DirectLatencyPolicy {
    private var predictedMs = 16_000L
    private var predictedTextMs = 5_000L
    val translationPredictionMillis get() = predictedTextMs
    val predictionMillis get() = predictedMs
    val maxLagMillis get() = (predictedMs + 16_000L).coerceIn(24_000L, 36_000L)

    fun ageMillis(endUs: Long, positionUs: Long): Long =
        if (positionUs == Long.MIN_VALUE) 0 else ((positionUs - endUs) / 1000).coerceAtLeast(0)

    fun admit(endUs: Long, positionUs: Long, forecastMs: Long = predictedMs): Boolean =
        ageMillis(endUs, positionUs) <= maxLagMillis - forecastMs.coerceAtLeast(0)

    fun expired(endUs: Long, positionUs: Long, reserveMs: Long = 0): Boolean =
        ageMillis(endUs, positionUs) > maxLagMillis - reserveMs.coerceIn(0, 12_000L)

    fun observe(elapsedMs: Long, translationMs: Long = predictedTextMs) {
        val sample = elapsedMs.coerceIn(4_000L, 28_000L)
        predictedMs = (predictedMs * 3 + sample) / 4
        predictedTextMs = (predictedTextMs * 3 + translationMs.coerceIn(1_000L, 12_000L)) / 4
    }
}