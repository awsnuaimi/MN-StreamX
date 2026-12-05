package mnstudio.apps.mnstreamx.domain.performance

import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.pow
import kotlin.math.roundToInt

/** Local, opaque identifiers. Never included in exported diagnostics. */
internal data class StabilityIdentity(val endpoint: String, val channel: String, val profile: String) {
    companion object {
        fun from(url: String, id: String, caption: Boolean): StabilityIdentity? = try {
            val uri = URI(url)
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            val host = uri.host?.lowercase(Locale.ROOT)
            if (host == null || scheme !in setOf("http", "https") || id.isBlank()) null else {
                val port = if (uri.port >= 0) uri.port else if (scheme == "https") 443 else 80
                val endpoint = digest("endpoint|$scheme|$host|$port")
                val channel = digest("channel|$endpoint|$id")
                val format = when {
                    uri.path.orEmpty().endsWith(".m3u8", true) -> "HLS"
                    uri.path.orEmpty().endsWith(".ts", true) -> "TS"
                    else -> "UNKNOWN"
                }
                StabilityIdentity(endpoint, channel, digest("profile|$channel|$format|$caption"))
            }
        } catch (_: Exception) { null }

        private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}

internal enum class StabilityConnection { UNKNOWN, OFFLINE, UNVALIDATED, VALIDATED }

data class StabilityEvidence(
    val captionTap: Boolean,
    val validPlayMs: Long = 0,
    val lowBuffer: Int = 0,
    val outputWithBuffer: Int = 0,
    val offline: Int = 0,
    val access: Int = 0,
    val rateLimited: Int = 0,
    val server5xx: Int = 0,
    val ambiguous: Int = 0,
    // Internal observation times: never rendered in the exported report.
    val lastOfflineAtMs: Long? = null,
    val lastServer5xxAtMs: Long? = null,
    val lowBufferPoints: Double? = null,
    val lowBufferPointsAtMs: Long? = null
) {
    internal val clean get() = lowBuffer == 0 && outputWithBuffer == 0 && offline == 0 &&
        access == 0 && rateLimited == 0 && server5xx == 0 && ambiguous == 0
    internal val useful get() = validPlayMs >= 120_000L || !clean
}

/** Main/player-thread observations. Validated network is not proof of good Wi-Fi. */
internal class StabilityEvidenceCollector(captionTap: Boolean,
    private val wallTimeMs: () -> Long = System::currentTimeMillis) {
    private var evidence = StabilityEvidence(captionTap)
    private var connection = StabilityConnection.UNKNOWN
    private var previousProgress: Long? = null
    private var pending: Pending? = null
    private data class Pending(val trigger: LivePlaybackInterruptionTrigger, val buffer: Long?,
        var validated: Boolean, var error: Boolean = false)

    fun connectionChanged(value: StabilityConnection) {
        if (value == StabilityConnection.OFFLINE && connection != value) {
            evidence = evidence.copy(offline = inc(evidence.offline), lastOfflineAtMs = wallTimeMs())
        }
        connection = value
        if (value != StabilityConnection.VALIDATED) {
            previousProgress = null
            pending?.validated = false
        }
    }

    fun progress(now: Long) {
        if (connection != StabilityConnection.VALIDATED) { previousProgress = null; return }
        val elapsed = previousProgress?.let { now - it } ?: 0L
        // Do not credit wall time when paused, suspended or when the sampling job was stalled.
        if (elapsed in 1..2_000L) evidence = evidence.copy(validPlayMs =
            (evidence.validPlayMs + elapsed).coerceAtMost(604_800_000L))
        previousProgress = now
    }

    fun resetProgress() { previousProgress = null }
    fun begin(trigger: LivePlaybackInterruptionTrigger, bufferMs: Long?) {
        resetProgress()
        pending = Pending(trigger, bufferMs?.takeIf { it >= 0 }, connection == StabilityConnection.VALIDATED)
    }

    fun error(status: Int?) {
        resetProgress()
        pending?.error = true
        evidence = when {
            status in listOf(401, 403, 407, 451) -> evidence.copy(access = inc(evidence.access))
            status in listOf(429, 458) -> evidence.copy(rateLimited = inc(evidence.rateLimited))
            status != null && status in 500..599 && connection == StabilityConnection.VALIDATED ->
                evidence.copy(server5xx = inc(evidence.server5xx), lastServer5xxAtMs = wallTimeMs())
            else -> evidence.copy(ambiguous = inc(evidence.ambiguous))
        }
    }

    fun end(incident: LivePlaybackInterruption) {
        val event = pending ?: return
        pending = null
        if (incident.durationMs < 500L || event.error || incident.errorCount > 0) return
        if (incident.outcome != LivePlaybackInterruptionOutcome.RECOVERED) {
            evidence = evidence.copy(ambiguous = inc(evidence.ambiguous)); return
        }
        if (!event.validated || connection != StabilityConnection.VALIDATED || incident.networkWaitMs > 0) {
            evidence = evidence.copy(ambiguous = inc(evidence.ambiguous)); return
        }
        evidence = when {
            event.trigger == LivePlaybackInterruptionTrigger.BUFFERING && event.buffer != null && event.buffer <= 1_000L ->
                recordLowBuffer()
            event.trigger == LivePlaybackInterruptionTrigger.OUTPUT_STALLED && event.buffer != null && event.buffer >= 3_000L ->
                evidence.copy(outputWithBuffer = inc(evidence.outputWithBuffer))
            else -> evidence.copy(ambiguous = inc(evidence.ambiguous))
        }
    }

    private fun recordLowBuffer(): StabilityEvidence {
        val at = wallTimeMs()
        val previous = evidence.lowBufferPointsAtMs?.let { previousAt ->
            (evidence.lowBufferPoints ?: 0.0) * stabilityDecay(previousAt, at)
        } ?: 0.0
        return evidence.copy(lowBuffer = inc(evidence.lowBuffer), lowBufferPoints = (previous + 12.0).coerceAtMost(60.0),
            lowBufferPointsAtMs = at)
    }

    fun snapshot() = evidence
    private fun inc(value: Int) = (value + 1).coerceAtMost(1_000_000)
}

enum class StabilityRecommendation { UNKNOWN, NORMAL, HIGH, MAXIMUM }
enum class StabilityMemoryStatus { ACTIVE, QUEUED, SAVED, MEMORY_ONLY, SKIPPED, UNAVAILABLE }
/** Reason for a lookup; expired records may already have been pruned. */
enum class StabilityLookupReason { UNSPECIFIED, NO_RECORD, EXPIRED, CLOCK_ROLLBACK, INSUFFICIENT_EVIDENCE, INCONCLUSIVE_SCORE, AVAILABLE }

data class StabilityMemoryResult(
    val status: StabilityMemoryStatus,
    val priorScore: Int? = null,
    val score: Int? = null,
    val recommendation: StabilityRecommendation = StabilityRecommendation.UNKNOWN,
    val provider5xxChannels: Int = 0,
    val recentOffline: Boolean = false,
    val lookupReason: StabilityLookupReason = StabilityLookupReason.UNSPECIFIED
)

internal data class StabilityRisk(val points: Double, val observedMs: Long, val updatedAt: Long)
internal data class StabilityServerEvent(val endpoint: String, val channel: String, val at: Long)
internal data class StabilityLedgerState(
    val profiles: Map<String, StabilityRisk> = emptyMap(),
    val serverEvents: List<StabilityServerEvent> = emptyList(),
    val offlineAt: Long? = null
)

/** Bounded ledger; S3 reads recommendations only at a new channel selection. */
internal class StabilityLedger(initial: StabilityLedgerState = StabilityLedgerState()) {
    private val profiles = initial.profiles.toMutableMap()
    private val serverEvents = initial.serverEvents.toMutableList()
    private var offlineAt = initial.offlineAt

    fun update(key: StabilityIdentity, evidence: StabilityEvidence, now: Long): StabilityMemoryResult {
        prune(now)
        val previous = profiles[key.profile]?.let { decay(it, now) }
        val prior = score(previous)
        val penalty = evidence.lowBufferPointsAtMs?.let { at ->
            (evidence.lowBufferPoints ?: 0.0).coerceIn(0.0, 60.0) * stabilityDecay(at, now)
        } ?: (evidence.lowBuffer.coerceAtMost(5) * 12).toDouble()
        if (penalty >= 1.0 || (evidence.clean && evidence.validPlayMs >= 120_000L)) {
            val credit = if (evidence.clean) (evidence.validPlayMs / 120_000L * 6).coerceAtMost(12).toDouble() else 0.0
            val observed = ((previous?.observedMs ?: 0L) + evidence.validPlayMs).coerceAtMost(3_600_000L)
            profiles[key.profile] = StabilityRisk(((previous?.points ?: 0.0) + penalty - credit).coerceIn(0.0, 100.0), observed, now)
        }
        evidence.lastServer5xxAtMs?.takeIf { evidence.server5xx > 0 && now - it in 0..EVENT_WINDOW_MS }?.let { at ->
            val previousEvent = serverEvents.firstOrNull { it.endpoint == key.endpoint && it.channel == key.channel }
            if (previousEvent == null || at >= previousEvent.at) {
                serverEvents.removeAll { it.endpoint == key.endpoint && it.channel == key.channel }
                serverEvents.add(StabilityServerEvent(key.endpoint, key.channel, at))
            }
        }
        evidence.lastOfflineAtMs?.takeIf { evidence.offline > 0 && now - it in 0..EVENT_WINDOW_MS }?.let { at ->
            offlineAt = maxOf(offlineAt ?: at, at)
        }
        prune(now)
        return lookup(key, now).copy(status = StabilityMemoryStatus.SAVED, priorScore = prior)
    }

    fun lookup(key: StabilityIdentity, now: Long): StabilityMemoryResult =
        recommendation(state(), key, now)

    companion object {
        const val HALF_LIFE = 120 * 60 * 1_000L
        const val TTL = 24 * 60 * 60 * 1_000L
        // Provider/network events remain recent for only 30 minutes.
        const val EVENT_WINDOW_MS = 30 * 60 * 1_000L
        private const val HIGH_RISK_FLOOR = 36.0
        const val MAX_PROFILES = 128
        const val MAX_SERVER_EVENTS = 64

        /** Reads an immutable published state without refreshing TTL or changing any score. */
        fun recommendation(state: StabilityLedgerState, key: StabilityIdentity, now: Long): StabilityMemoryResult {
            val stored = state.profiles[key.profile]
            val current = stored?.takeIf { now - it.updatedAt in 0..TTL }?.let { decay(it, now) }
            val currentScore = score(current)
            val recommendation = when {
                    currentScore == null -> StabilityRecommendation.UNKNOWN
                    currentScore <= 40 -> StabilityRecommendation.MAXIMUM
                    currentScore <= 64 -> StabilityRecommendation.HIGH
                    currentScore >= 80 && (current?.observedMs ?: 0L) >= 120_000L -> StabilityRecommendation.NORMAL
                    else -> StabilityRecommendation.UNKNOWN
            }
            val reason = when {
                stored == null -> StabilityLookupReason.NO_RECORD
                now < stored.updatedAt -> StabilityLookupReason.CLOCK_ROLLBACK
                current == null -> StabilityLookupReason.EXPIRED
                currentScore == null -> StabilityLookupReason.INSUFFICIENT_EVIDENCE
                recommendation == StabilityRecommendation.UNKNOWN -> StabilityLookupReason.INCONCLUSIVE_SCORE
                else -> StabilityLookupReason.AVAILABLE
            }
            return StabilityMemoryResult(StabilityMemoryStatus.ACTIVE, currentScore, currentScore,
                recommendation, state.serverEvents.count { it.endpoint == key.endpoint && now - it.at in 0..EVENT_WINDOW_MS },
                state.offlineAt?.let { now - it in 0..EVENT_WINDOW_MS } == true, reason)
        }

        private fun score(value: StabilityRisk?): Int? = value?.takeIf { it.observedMs >= 120_000 || it.points > HIGH_RISK_FLOOR - 0.5 }
            ?.let { (100.0 - it.points).roundToInt().coerceIn(0, 100) }
        private fun decay(value: StabilityRisk, now: Long): StabilityRisk {
            val factor = stabilityDecay(value.updatedAt, now)
            // Time may soften MAXIMUM to HIGH, but cannot clear established HIGH by itself.
            // A validated clean session applies credit in update(); TTL still expires old records.
            val floor = if (value.points > HIGH_RISK_FLOOR - 0.5) minOf(value.points, HIGH_RISK_FLOOR) else 0.0
            return StabilityRisk(maxOf(value.points * factor, floor), (value.observedMs * factor).toLong(), now)
        }
    }

    private fun prune(now: Long) {
        profiles.entries.removeAll { now - it.value.updatedAt !in 0..TTL }
        while (profiles.size > MAX_PROFILES) profiles.remove(profiles.minByOrNull { it.value.updatedAt }!!.key)
        serverEvents.removeAll { now - it.at !in 0..EVENT_WINDOW_MS }
        while (serverEvents.size > MAX_SERVER_EVENTS) serverEvents.removeAt(serverEvents.indices.minByOrNull { serverEvents[it].at }!!)
        offlineAt = offlineAt?.takeIf { now - it in 0..EVENT_WINDOW_MS }
    }
    fun state() = StabilityLedgerState(profiles.toMap(), serverEvents.toList(), offlineAt)

}

private fun stabilityDecay(at: Long, now: Long): Double =
    if (at > now || now - at > StabilityLedger.TTL) 0.0
    else 0.5.pow((now - at) / StabilityLedger.HALF_LIFE.toDouble())

internal fun interface StabilityMemorySink {
    fun submit(key: StabilityIdentity, evidence: StabilityEvidence, complete: (StabilityMemoryResult) -> Unit): Boolean
}