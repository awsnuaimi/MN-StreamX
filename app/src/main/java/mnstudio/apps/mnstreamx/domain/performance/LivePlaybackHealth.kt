package mnstudio.apps.mnstreamx.domain.performance

import java.util.ArrayDeque
import mnstudio.apps.mnstreamx.domain.model.LiveRecoveryPhase

/** Non-identifying, process-local live TV telemetry. No URLs or channel IDs are retained. */
data class LivePlaybackHealthSummary(
    val durationMs: Long,
    val firstFrameMs: Long?,
    val bufferingEvents: Int,
    val bufferingMs: Long,
    val longestBufferMs: Long,
    val recoveryAttempts: Int,
    val playerErrors: Int,
    val finished: Boolean,
    val interruptionCount: Int = 0,
    val interruptions: List<LivePlaybackInterruption> = emptyList(),
    val stability: LiveStabilitySummary? = null,
    val stabilityEvidence: StabilityEvidence? = null,
    val stabilityMemory: StabilityMemoryResult? = null,
    val bufferDecision: LiveBufferDecisionSnapshot? = null,
    val streamDetail: LiveStreamDetail? = null,
    val hlsDetail: HlsLiveEdgeDetail? = null,
    val formatDetail: LiveFormatDetail? = null,
    val watchdogBlockers: Map<LiveWatchdogBlocker, Int> = emptyMap(),
    val integrityCorrelatedOnsets: Int = 0,
    val integrityCorrelationMaxMs: Long = 0,
    val integrityQualifiedSamples: Int = 0,
    val integrityEarlyRequests: Int = 0,
    val formatOutputConfirmed: Boolean = false,
    val preferences: LiveStabilityPreferences? = null,
    val runtimeRetryRequests: Int = 0,
    val starvationQualifiedSamples: Int = 0,
    val starvationEarlyRequests: Int = 0,
    val allocatorLifecycle: LiveAllocatorLifecycleSnapshot? = null,
    val terminalIdleMs: Long = 0L,
    val interruptionElapsedMs: Long = 0L
)

enum class LivePlaybackInterruptionOutcome { ACTIVE, RECOVERED, FAILED, STOPPED }

enum class LivePlaybackErrorOrigin { PLAYER, NETWORK_TIMEOUT, WATCHDOG, SOURCE_ENDED, PREPARE }
enum class LivePlaybackErrorStage { PLAYBACK, BUFFERING, WAITING_NETWORK, WAITING_RETRY, CONNECTING, LOADING }

data class LivePlaybackError(
    val origin: LivePlaybackErrorOrigin,
    val code: Int,
    val httpStatus: Int?,
    val retryable: Boolean
)

data class LivePlaybackInterruptionError(
    val error: LivePlaybackError,
    val offsetMs: Long,
    val stage: LivePlaybackErrorStage,
    val attempt: Int
)

data class LivePlaybackInterruption(
    val durationMs: Long,
    val networkWaitMs: Long,
    val retryAfterWaitMs: Long,
    val retryDelayMs: Long,
    val loadingMs: Long,
    val attempts: Int,
    val outcome: LivePlaybackInterruptionOutcome,
    val connectingMs: Long = 0L,
    val errorCount: Int = 0,
    val errors: List<LivePlaybackInterruptionError> = emptyList()
)

/** Tracks one selected channel across its automatic reconnect attempts. No timers or jobs. */
internal class LivePlaybackHealthSession(
    private val nowMs: () -> Long,
    private val startedAt: Long = nowMs(),
    private val history: LivePlaybackHistorySink? = null,
    private val wallTimeMs: () -> Long = System::currentTimeMillis,
    private val stabilityIdentity: StabilityIdentity? = null,
    private val memorySink: StabilityMemorySink? = null,
    captionTap: Boolean = false,
    private var bufferDecision: AdaptiveBufferDecision? = null
) {
    private val stability = LiveStabilityTelemetry(nowMs)
    private val streamDetail = LiveStreamTelemetry(startedAt)
    private var hlsDetail: HlsLiveEdgeTelemetry? = null
    private var formatDetail: LiveFormatDetail? = null
    private var preferences: LiveStabilityPreferences? = null
    @Synchronized fun stabilityPreferences(value: LiveStabilityPreferences) { if (endedAt == null) preferences = value }
    private val watchdogBlockers = linkedMapOf<LiveWatchdogBlocker, Int>()
    private var integrityCorrelatedOnsets = 0
    private var integrityCorrelationMaxMs = 0L
    private var integrityQualifiedSamples = 0
    private var integrityEarlyRequests = 0
    private var formatOutputConfirmed = false
    val allocatorLifecycle = LiveAllocatorLifecycle()
    private var runtimeRetryRequests = 0
    private var starvationQualifiedSamples = 0
    private var starvationEarlyRequests = 0
    private var terminalSince: Long? = null
    private var terminalElapsedMs = 0L
    private var interruptionElapsedMs = 0L

    @Synchronized fun runtimeRetryRequested() {
        if (endedAt == null) runtimeRetryRequests = (runtimeRetryRequests + 1).coerceAtMost(1_000_000)
    }
    @Synchronized fun starvationQualified() {
        if (endedAt == null) starvationQualifiedSamples = (starvationQualifiedSamples + 1).coerceAtMost(1_000_000)
    }
    private fun terminalIdleAt(end: Long) = (terminalElapsedMs +
        (terminalSince?.let { elapsed(it, end) } ?: 0L)).coerceAtMost(MAX_DURATION_MS)


    @Synchronized fun integritySample(sample: LiveBufferIntegrityGuard.Sample) {
        if (endedAt != null) return
        sample.correlationMs?.let {
            integrityCorrelatedOnsets = (integrityCorrelatedOnsets + 1).coerceAtMost(1_000_000)
            integrityCorrelationMaxMs = maxOf(integrityCorrelationMaxMs, it)
        }
        if (sample.qualified) integrityQualifiedSamples = (integrityQualifiedSamples + 1).coerceAtMost(1_000_000)
    }

    @Synchronized fun formatOutputProgress() { if (endedAt == null) formatOutputConfirmed = true }

    @Synchronized fun watchdogSample(blocker: LiveWatchdogBlocker) {
        if (endedAt != null) return
        watchdogBlockers[blocker] = ((watchdogBlockers[blocker] ?: 0) + 1).coerceAtMost(1_000_000)
    }

    @Synchronized fun formatSelection(detail: LiveFormatDetail, decision: AdaptiveBufferDecision? = null) {
        if (endedAt != null) return
        formatDetail = detail
        if (decision != null) bufferDecision = decision
    }
    private val evidence = StabilityEvidenceCollector(captionTap, wallTimeMs)
    @Volatile private var memoryResult = StabilityMemoryResult(StabilityMemoryStatus.ACTIVE)

    @Synchronized fun stabilityConnectionChanged(value: StabilityConnection) {
        if (endedAt == null) evidence.connectionChanged(value)
    }
    private var endedAt: Long? = null
    private var firstFrameAt: Long? = null
    private var bufferingSince: Long? = null
    private var bufferingEvents = 0
    private var bufferingMs = 0L
    private var longestBufferMs = 0L
    private var recoveryAttempts = 0
    private var playerErrors = 0
    private var playbackConfirmed = false
    private var interruptionCount = 0
    private var interruption: Interruption? = null
    private val recentInterruptions = ArrayDeque<LivePlaybackInterruption>()

    @Synchronized fun newTransferAttempt(): LiveTransferMeter {
        if (endedAt == null) {
            terminalElapsedMs = terminalIdleAt(nowMs())
            terminalSince = null
        }
        evidence.resetProgress()
        streamDetail.resetSample()
        return stability.newAttempt()
    }

    @Synchronized fun newHlsAttempt(): HlsLiveEdgeTelemetry {
        hlsDetail?.close()
        formatOutputConfirmed = false
        return HlsLiveEdgeTelemetry().also {
            if (endedAt == null) hlsDetail = it else it.close()
        }
    }

    @Synchronized fun setStreamFormat(hint: LiveStreamFormatHint) {
        if (endedAt == null) streamDetail.format(hint)
    }

    @Synchronized fun sampleStream(positionMs: Long, bufferMs: Long, playing: Boolean,
        buffering: Boolean, loading: Boolean, load: LiveLoadObservation?): LiveTransportDetail? {
        if (endedAt != null) return null
        val transport = stability.transportDetail()
        streamDetail.sample(nowMs(), positionMs, bufferMs, playing, buffering, loading, load, transport)
        return transport
    }

    @Synchronized fun resetStreamSample() { streamDetail.resetSample() }

    @Synchronized fun sampleBuffer(bufferMs: Long, bitrateKbps: Long?) {
        if (endedAt == null) stability.sampleBuffer(bufferMs, bitrateKbps)
    }

    @Synchronized fun resetOutputProbe() {
        stability.resetOutput()
        evidence.resetProgress()
    }

    @Synchronized fun observeOutput(advanced: Boolean, bufferMs: Long? = null) {
        if (endedAt != null) return
        if (advanced) {
            stability.sampleOutput(true)
            playbackAdvanced()
        } else {
            evidence.resetProgress()
            if (playbackConfirmed && interruption == null && stability.sampleOutput(false)) {
                playbackStalled(bufferMs)
            }
        }
    }

    @Synchronized fun buffering(bufferMs: Long? = null, loading: Boolean? = null,
        load: LiveLoadObservation? = null) {
        if (endedAt != null || bufferingSince != null) return
        val at = nowMs()
        if (playbackConfirmed) streamDetail.bufferingOnset(at, bufferMs, loading, load, stability.transportDetail())
        streamDetail.resetSample()
        stability.resetOutput()
        bufferingSince = at
        if (bufferingEvents < Int.MAX_VALUE) bufferingEvents++
        evidence.resetProgress()
        startInterruption(at, LivePlaybackInterruptionTrigger.BUFFERING, bufferMs)
    }

    @Synchronized fun bufferEnded() {
        if (endedAt != null) return
        closeBuffer(nowMs())
    }

    /** Return the selection latency once, even if a later attempt renders another first frame. */
    @Synchronized fun firstFrame(): Long? {
        if (endedAt != null || firstFrameAt != null) return null
        val now = nowMs()
        firstFrameAt = now
        return elapsed(startedAt, now)
    }

    @Synchronized fun retry() {
        if (endedAt != null) return
        stability.resetOutput()
        evidence.resetProgress()
        if (recoveryAttempts < Int.MAX_VALUE) recoveryAttempts++
        interruption?.let {
            if (it.attempts < Int.MAX_VALUE) it.attempts++
            saveInterruption(it, nowMs())
        }
    }

    @Synchronized fun error(
        retryAfterMs: Long = 0L,
        playbackAllowed: Boolean = true,
        details: LivePlaybackError? = null
    ) {
        if (endedAt != null) return
        streamDetail.error(details)
        stability.resetOutput()
        if (playerErrors < Int.MAX_VALUE) playerErrors++
        if (playbackAllowed) evidence.error(details?.httpStatus)
        val at = nowMs()
        val wasBuffering = bufferingSince != null
        closeBuffer(at)
        if (playbackAllowed) startInterruption(at, LivePlaybackInterruptionTrigger.PLAYER_ERROR)
        interruption?.let {
            it.advanceTo(at)
            it.retryNotBeforeMs = at + retryAfterMs.coerceIn(0L, MAX_DURATION_MS)
            if (details != null) it.recordError(details, wasBuffering)
            saveInterruption(it, at)
        }
    }

    @Synchronized fun recoveryPolicy(event: mnstudio.apps.mnstreamx.domain.model.LiveRecoveryPolicyEvent) {
        if (endedAt != null) return
        if (event == mnstudio.apps.mnstreamx.domain.model.LiveRecoveryPolicyEvent.BUFFER_INTEGRITY_WATCHDOG) {
            integrityEarlyRequests = (integrityEarlyRequests + 1).coerceAtMost(1_000_000)
        }
        if (event == mnstudio.apps.mnstreamx.domain.model.LiveRecoveryPolicyEvent.BUFFER_STARVATION_WATCHDOG) {
            starvationEarlyRequests = (starvationEarlyRequests + 1).coerceAtMost(1_000_000)
        }
        streamDetail.policy(event)
    }

    @Synchronized fun recoveryChanged(phase: LiveRecoveryPhase) {
        if (endedAt != null) return
        streamDetail.phase(phase)
        val at = nowMs()
        if (phase == LiveRecoveryPhase.FAILED && terminalSince == null) terminalSince = at
        if (!playbackConfirmed) return
        if (phase == LiveRecoveryPhase.WAITING_NETWORK) startInterruption(at, LivePlaybackInterruptionTrigger.NETWORK_WAIT)
        interruption?.let {
            val changed = it.phase != phase || (phase == LiveRecoveryPhase.CONNECTING && it.httpOpen)
            it.advanceTo(at)
            it.phase = phase
            if (phase == LiveRecoveryPhase.CONNECTING) it.httpOpen = false
            if (phase == LiveRecoveryPhase.FAILED) recordInterruption(at, LivePlaybackInterruptionOutcome.FAILED)
            else if (changed) saveInterruption(it, at)
        }
    }

    @Synchronized fun httpOpened() {
        val current = interruption ?: return
        if (current.phase != LiveRecoveryPhase.CONNECTING || current.httpOpen) return
        val at = nowMs()
        current.advanceTo(at)
        current.httpOpen = true
        saveInterruption(current, at)
    }

    @Synchronized fun playbackStalled(bufferMs: Long? = null) {
        if (endedAt == null && playbackConfirmed && interruption == null) {
            startInterruption(nowMs(), LivePlaybackInterruptionTrigger.OUTPUT_STALLED, bufferMs)
        }
    }

    @Synchronized fun playbackAdvanced() {
        if (endedAt != null) return
        evidence.progress(nowMs())
        if (playbackConfirmed && interruption == null) return
        playbackConfirmed = true
        recordInterruption(nowMs(), LivePlaybackInterruptionOutcome.RECOVERED)
    }

    @Synchronized fun playbackSuspended() {
        if (endedAt != null) return
        val at = nowMs()
        closeBuffer(at)
        recordInterruption(at, LivePlaybackInterruptionOutcome.STOPPED)
        streamDetail.resetSample()
        stability.resetOutput()
        evidence.resetProgress()
        playbackConfirmed = false
    }

    @Synchronized fun finish() {
        if (endedAt != null) return
        val at = nowMs()
        closeBuffer(at)
        recordInterruption(at, LivePlaybackInterruptionOutcome.STOPPED)
        stability.finish()
        endedAt = at
        hlsDetail?.close()
        val observed = evidence.snapshot()
        val key = stabilityIdentity
        val sink = memorySink
        memoryResult = StabilityMemoryResult(when {
            formatDetail?.mixed == true -> StabilityMemoryStatus.SKIPPED
            key == null || sink == null -> StabilityMemoryStatus.UNAVAILABLE
            else -> StabilityMemoryStatus.QUEUED
        })
        if (memoryResult.status == StabilityMemoryStatus.QUEUED && key != null && sink != null) {
            val queued = try { sink.submit(key, observed) { memoryResult = it } }
                catch (_: RuntimeException) { false }
            if (!queued) {
                memoryResult = StabilityMemoryResult(StabilityMemoryStatus.UNAVAILABLE)
            }
        }
    }

    @Synchronized fun snapshot(): LivePlaybackHealthSummary {
        val end = endedAt ?: nowMs()
        val pending = bufferingSince?.let { elapsed(it, end) } ?: 0L
        return LivePlaybackHealthSummary(
            durationMs = elapsed(startedAt, end),
            firstFrameMs = firstFrameAt?.let { elapsed(startedAt, it) },
            bufferingEvents = bufferingEvents,
            bufferingMs = (bufferingMs + pending).coerceAtMost(MAX_DURATION_MS),
            longestBufferMs = maxOf(longestBufferMs, pending),
            recoveryAttempts = recoveryAttempts,
            playerErrors = playerErrors,
            finished = endedAt != null,
            interruptionCount = interruptionCount,
            interruptions = buildList {
                interruption?.let { add(it.snapshot(end, LivePlaybackInterruptionOutcome.ACTIVE)) }
                addAll(recentInterruptions.take(MAX_INTERRUPTION_DETAILS - size))
            },
            stability = stability.snapshot(),
            stabilityEvidence = evidence.snapshot().takeIf { stabilityIdentity != null },
            stabilityMemory = memoryResult.takeIf { stabilityIdentity != null },
            bufferDecision = bufferDecision?.snapshot(),
            streamDetail = streamDetail.snapshot(stability.transportDetail()),
            hlsDetail = hlsDetail?.snapshot(),
            formatDetail = formatDetail, watchdogBlockers = watchdogBlockers.toMap(),
            integrityCorrelatedOnsets = integrityCorrelatedOnsets, integrityCorrelationMaxMs = integrityCorrelationMaxMs,
            integrityQualifiedSamples = integrityQualifiedSamples, integrityEarlyRequests = integrityEarlyRequests,
            formatOutputConfirmed = formatOutputConfirmed, preferences = preferences,
            runtimeRetryRequests = runtimeRetryRequests, starvationQualifiedSamples = starvationQualifiedSamples,
            starvationEarlyRequests = starvationEarlyRequests, allocatorLifecycle = allocatorLifecycle.snapshot(),
            terminalIdleMs = terminalIdleAt(end), interruptionElapsedMs = (interruptionElapsedMs +
                (interruption?.snapshot(end, LivePlaybackInterruptionOutcome.ACTIVE)?.durationMs ?: 0L))
                .coerceAtMost(MAX_DURATION_MS)
        )
    }

    private fun startInterruption(at: Long, trigger: LivePlaybackInterruptionTrigger, bufferMs: Long? = null) {
        if (!playbackConfirmed || interruption != null) return
        val current = Interruption(at, if (history != null) wallTimeMs() else 0L, trigger)
        interruption = current
        evidence.begin(trigger, bufferMs?.takeIf(LiveTimelineIntegrity::plausible))
        if (interruptionCount < Int.MAX_VALUE) interruptionCount++
        saveInterruption(current, at, isStart = true)
    }

    private fun recordInterruption(at: Long, outcome: LivePlaybackInterruptionOutcome) {
        val current = interruption ?: return
        interruption = null
        val summary = current.snapshot(at, outcome)
        interruptionElapsedMs = (interruptionElapsedMs + summary.durationMs).coerceAtMost(MAX_DURATION_MS)
        evidence.end(summary)
        recentInterruptions.addFirst(summary)
        if (recentInterruptions.size > MAX_INTERRUPTION_DETAILS) recentInterruptions.removeLast()
        history?.record(current.historyKey, current.historyEntry(wallTimeMs(), summary), isStart = false)
    }

    private fun saveInterruption(current: Interruption, at: Long, isStart: Boolean = false) {
        val sink = history ?: return
        val summary = current.snapshot(at, LivePlaybackInterruptionOutcome.ACTIVE)
        sink.record(current.historyKey, current.historyEntry(wallTimeMs(), summary), isStart)
    }

    private fun closeBuffer(at: Long) {
        val start = bufferingSince ?: return
        val duration = elapsed(start, at)
        bufferingMs = (bufferingMs + duration).coerceAtMost(MAX_DURATION_MS)
        longestBufferMs = maxOf(longestBufferMs, duration)
        bufferingSince = null
    }

    private fun elapsed(start: Long, end: Long) = (end - start).coerceIn(0L, MAX_DURATION_MS)

    private class Interruption(
        private val startedAt: Long,
        private val wallStartedAt: Long,
        private val trigger: LivePlaybackInterruptionTrigger
    ) {
        val historyKey = Any()
        var phase = LiveRecoveryPhase.NONE
        var retryNotBeforeMs = 0L
        var attempts = 0
        var httpOpen = false
        private var updatedAt = startedAt
        private var networkWaitMs = 0L
        private var retryAfterWaitMs = 0L
        private var retryDelayMs = 0L
        private var loadingMs = 0L
        private var connectingMs = 0L
        private var errorCount = 0
        private val errors = ArrayList<LivePlaybackInterruptionError>(MAX_ERROR_DETAILS)

        fun historyEntry(observedAt: Long, summary: LivePlaybackInterruption) =
            LivePlaybackHistoryEntry(wallStartedAt, observedAt, trigger, phase,
                phase == LiveRecoveryPhase.CONNECTING && httpOpen, summary)

        fun recordError(error: LivePlaybackError, wasBuffering: Boolean) {
            val stage = when (phase) {
                LiveRecoveryPhase.WAITING_NETWORK -> LivePlaybackErrorStage.WAITING_NETWORK
                LiveRecoveryPhase.SCHEDULED -> LivePlaybackErrorStage.WAITING_RETRY
                LiveRecoveryPhase.CONNECTING -> if (httpOpen) LivePlaybackErrorStage.LOADING else LivePlaybackErrorStage.CONNECTING
                else -> if (wasBuffering) LivePlaybackErrorStage.BUFFERING else LivePlaybackErrorStage.PLAYBACK
            }
            if (errorCount < Int.MAX_VALUE) errorCount++
            // Keep the triggering error and the latest failures even during a long source outage.
            if (errors.size == MAX_ERROR_DETAILS) errors.removeAt(1)
            errors.add(LivePlaybackInterruptionError(error, updatedAt - startedAt, stage, attempts))
        }

        fun advanceTo(at: Long) {
            val end = at.coerceIn(updatedAt, startedAt + MAX_DURATION_MS)
            val duration = end - updatedAt
            when (phase) {
                LiveRecoveryPhase.WAITING_NETWORK -> networkWaitMs += duration
                LiveRecoveryPhase.SCHEDULED -> {
                    val serverDelay = (retryNotBeforeMs - updatedAt).coerceIn(0L, duration)
                    retryAfterWaitMs += serverDelay
                    retryDelayMs += duration - serverDelay
                }
                LiveRecoveryPhase.CONNECTING -> if (httpOpen) loadingMs += duration else connectingMs += duration
                else -> loadingMs += duration
            }
            updatedAt = end
        }

        fun snapshot(at: Long, outcome: LivePlaybackInterruptionOutcome): LivePlaybackInterruption {
            val end = at.coerceIn(updatedAt, startedAt + MAX_DURATION_MS)
            val pending = end - updatedAt
            val network = if (phase == LiveRecoveryPhase.WAITING_NETWORK) pending else 0L
            val waiting = if (phase == LiveRecoveryPhase.SCHEDULED) pending else 0L
            val server = (retryNotBeforeMs - updatedAt).coerceIn(0L, waiting)
            val connecting = if (phase == LiveRecoveryPhase.CONNECTING && !httpOpen) pending else 0L
            return LivePlaybackInterruption(
                end - startedAt,
                networkWaitMs + network,
                retryAfterWaitMs + server,
                retryDelayMs + waiting - server,
                loadingMs + pending - network - waiting - connecting,
                attempts,
                outcome,
                connectingMs + connecting,
                errorCount,
                errors.toList()
            )
        }
    }

    companion object {
        const val MAX_DURATION_MS = 7L * 24 * 60 * 60 * 1000
        const val MAX_INTERRUPTION_DETAILS = 6
        const val MAX_ERROR_DETAILS = 3
    }
}

/** Compact, non-identifying summary of an evicted finished long selection. */
data class LiveLongSelectionSummary(val durationMs: Long, val validPlayMs: Long?,
    val interruptions: Int, val retries: Int, val errors: Int, val format: LiveStreamFormatHint?,
    val suspectSamples: Int, val observedMs: Long? = null, val terminalIdleMs: Long = 0L)

/** Fixed eight-session window plus four compact summaries of evicted long selections. */
internal class LivePlaybackHealthRecorder(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val sessions = ArrayDeque<LivePlaybackHealthSession>()
    private val longSelections = ArrayDeque<LiveLongSelectionSummary>()

    @Synchronized fun begin(history: LivePlaybackHistorySink? = null,
        identity: StabilityIdentity? = null, memory: StabilityMemorySink? = null,
        captionTap: Boolean = false, bufferDecision: AdaptiveBufferDecision? = null): LivePlaybackHealthSession {
        val session = LivePlaybackHealthSession(nowMs, history = history, stabilityIdentity = identity,
            memorySink = memory, captionTap = captionTap, bufferDecision = bufferDecision)
        sessions.addFirst(session)
        while (sessions.size > LIMIT) {
            val evicted = sessions.removeLast().snapshot()
            if (evicted.finished && evicted.durationMs >= LONG_SELECTION_MS) {
                longSelections.addFirst(LiveLongSelectionSummary(evicted.durationMs,
                    evicted.stabilityEvidence?.validPlayMs, evicted.interruptionCount,
                    evicted.recoveryAttempts, evicted.playerErrors, evicted.streamDetail?.format,
                    evicted.streamDetail?.suspiciousBufferSamples ?: 0, evicted.streamDetail?.observedMs,
                    evicted.terminalIdleMs))
                while (longSelections.size > LONG_LIMIT) longSelections.removeLast()
            }
        }
        return session
    }

    @Synchronized fun snapshot(): List<LivePlaybackHealthSummary> = sessions.map { it.snapshot() }
    @Synchronized fun longSnapshot(): List<LiveLongSelectionSummary> = longSelections.toList()
    @Synchronized fun clear() { sessions.clear(); longSelections.clear() }

    companion object {
        const val LIMIT = 8
        const val LONG_LIMIT = 4
        const val LONG_SELECTION_MS = 30 * 60 * 1_000L
    }
}

internal object LivePlaybackHealthJournal {
    private val recorder = LivePlaybackHealthRecorder()
    @Volatile private var history: LivePlaybackHistorySink? = null

    fun attachHistory(sink: LivePlaybackHistorySink) { history = sink }
    fun begin(identity: StabilityIdentity? = null, memory: StabilityMemorySink? = null, captionTap: Boolean = false,
        bufferDecision: AdaptiveBufferDecision? = null) = recorder.begin(history, identity, memory, captionTap, bufferDecision)
    fun snapshot(): List<LivePlaybackHealthSummary> = recorder.snapshot()
    fun longSnapshot(): List<LiveLongSelectionSummary> = recorder.longSnapshot()
    fun clear() {
        recorder.clear()
        history?.clear()
    }
}
