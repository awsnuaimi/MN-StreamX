package mnstudio.apps.mnstreamx.domain.performance

/** Observations only. No stream URL, account, channel ID or network identifier. */
data class LiveStabilitySummary(
    val clearedSuspects: Int = 0,
    val confirmedOutputStalls: Int = 0,
    val bufferSamples: Int = 0,
    val bufferMinMs: Long? = null,
    val bufferLastMs: Long? = null,
    val bufferMaxMs: Long? = null,
    val declaredBitrateKbps: Long? = null,
    val transferBytes: Long = 0,
    val transferActiveMs: Long = 0
) {
    /** Active response-body transfer time, including slow reads; not link capacity. */
    val activeTransferKbps: Long? get() = if (transferActiveMs >= 1_000 && transferBytes > 0)
        transferBytes.coerceIn(0, MAX_BYTES) * 8 / transferActiveMs else null

    companion object { internal const val MAX_BYTES = 1_000_000_000_000L }
}

/** Confirm a stall only after three consecutive misses spanning at least two seconds.
 * This filter is for diagnostics only, not for the reconnection watchdog. */
internal class LiveOutputProbe {
    enum class Observation { NONE, CLEARED, CONFIRMED }
    private var firstMiss: Long? = null
    private var misses = 0
    private var confirmed = false

    fun sample(nowMs: Long, advanced: Boolean): Observation {
        if (advanced) {
            val cleared = firstMiss != null && !confirmed
            reset()
            return if (cleared) Observation.CLEARED else Observation.NONE
        }
        if (confirmed) return Observation.NONE
        val first = firstMiss ?: nowMs.also { firstMiss = it }
        misses = (misses + 1).coerceAtMost(3)
        if (misses >= 3 && nowMs - first >= 2_000L) {
            confirmed = true
            return Observation.CONFIRMED
        }
        return Observation.NONE
    }

    fun reset() { firstMiss = null; misses = 0; confirmed = false }
}

/** A bounded, per-attempt meter. Overlapping transfers share one elapsed-time interval.
 * Called on loader threads; report reads and close may occur on the player thread. */
internal class LiveTransferMeter(private val nowMs: () -> Long) {
    data class Snapshot(val bytes: Long, val activeMs: Long)
    private var active = 0
    private var since = 0L
    private var elapsed = 0L
    private var bytes = 0L
    private var closed = false
    private val details = LiveTransportDetailMeter()
    private var pendingReads = 0
    private var singleReadSince: Long? = null
    private var finishedReads = 0
    private var slowReads = 0
    private var readMaxMs = 0L

    /** Each token is the start time of one DataSource.read invocation. No URL or payload is retained.
     * Overlapping reads suppress the age until all have returned, so age cannot be attributed
     * to the wrong reader. A retired attempt never receives new measurement state. */
    @Synchronized fun readStarted(): Long {
        if (closed) return -1L
        val now = nowMs()
        pendingReads++
        singleReadSince = if (pendingReads == 1) now else null
        return now
    }

    @Synchronized fun readFinished(start: Long) {
        if (closed || start < 0L || pendingReads == 0) return
        pendingReads--
        singleReadSince = null
        val duration = (nowMs() - start).coerceIn(0L, MAX_MS)
        if (finishedReads < Int.MAX_VALUE) finishedReads++
        if (duration >= 2_000L && slowReads < Int.MAX_VALUE) slowReads++
        readMaxMs = maxOf(readMaxMs, duration)
    }

    @Synchronized fun start() {
        if (closed) return
        if (active == 0) {
            since = nowMs()
            details.bodyStarted(since)
        }
        active++
    }

    @Synchronized fun bytes(count: Int) {
        if (!closed && active > 0 && count > 0) {
            bytes = (bytes + count).coerceAtMost(LiveStabilitySummary.MAX_BYTES)
            details.bodyBytes(nowMs())
        }
    }

    @Synchronized fun end() {
        if (closed || active == 0) return
        active--
        if (active == 0) finishInterval()
    }

    @Synchronized fun close() {
        if (closed) return
        if (active > 0) finishInterval()
        active = 0
        closed = true
        pendingReads = 0
        singleReadSince = null
    }

    @Synchronized fun snapshot(): Snapshot = Snapshot(bytes, (elapsed +
        if (active > 0) interval() else 0L).coerceAtMost(MAX_MS))

    private fun interval() = (nowMs() - since).coerceIn(0L, MAX_MS)
    private fun finishInterval() {
        val now = nowMs()
        elapsed = (elapsed + (now - since).coerceIn(0L, MAX_MS)).coerceAtMost(MAX_MS)
        details.bodyEnded(now)
    }

    @Synchronized fun afterHeadersCompleted(elapsedMs: Long) {
        if (!closed) details.afterHeadersCompleted(elapsedMs)
    }

    @Synchronized fun responseHeaders(elapsedMs: Long) {
        if (!closed) details.responseHeaders(elapsedMs)
    }
    @Synchronized fun endedWithoutHeaders(elapsedMs: Long) {
        if (!closed) details.endedWithoutHeaders(elapsedMs)
    }
    @Synchronized fun detailSnapshot(): LiveTransportDetail {
        val now = nowMs()
        return details.snapshot(now).copy(pendingReads = pendingReads,
            pendingReadMs = singleReadSince?.let { (now - it).coerceIn(0L, MAX_MS) } ?: 0L,
            finishedReads = finishedReads, slowReads = slowReads, readMaxMs = readMaxMs)
    }

    private companion object { const val MAX_MS = 604_800_000L }
}

/** One selected channel, including retries. Only the latest attempt's transport is reported. */
internal class LiveStabilityTelemetry(private val nowMs: () -> Long) {
    private val probe = LiveOutputProbe()
    private var cleared = 0
    private var confirmed = 0
    private var samples = 0
    private var minMs: Long? = null
    private var lastMs: Long? = null
    private var maxMs: Long? = null
    private var bitrate: Long? = null
    private var transfer: LiveTransferMeter? = null

    fun sampleOutput(advanced: Boolean): Boolean = when (probe.sample(nowMs(), advanced)) {
        LiveOutputProbe.Observation.CLEARED -> { cleared = increment(cleared); false }
        LiveOutputProbe.Observation.CONFIRMED -> { confirmed = increment(confirmed); true }
        LiveOutputProbe.Observation.NONE -> false
    }
    fun resetOutput() = probe.reset()

    fun newAttempt(): LiveTransferMeter {
        resetOutput()
        transfer?.close()
        bitrate = null
        return LiveTransferMeter(nowMs).also { transfer = it }
    }

    fun sampleBuffer(bufferMs: Long, declaredBitrateKbps: Long?) {
        if (bufferMs < 0) return
        val value = bufferMs.coerceAtMost(604_800_000L)
        samples = increment(samples)
        minMs = minOf(minMs ?: value, value)
        maxMs = maxOf(maxMs ?: value, value)
        lastMs = value
        bitrate = declaredBitrateKbps?.takeIf { it in 1..1_000_000 }
    }

    fun finish() { resetOutput(); transfer?.close() }

    fun transportDetail() = transfer?.detailSnapshot()

    fun snapshot(): LiveStabilitySummary {
        val network = transfer?.snapshot()
        return LiveStabilitySummary(cleared, confirmed, samples, minMs, lastMs, maxMs, bitrate,
            network?.bytes ?: 0L, network?.activeMs ?: 0L)
    }

    private fun increment(value: Int) = if (value == Int.MAX_VALUE) value else value + 1
}