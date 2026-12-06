package mnstudio.apps.mnstreamx.domain.caption

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import mnstudio.apps.mnstreamx.domain.model.CaptionCue
import mnstudio.apps.mnstreamx.domain.model.CaptionProgress
import mnstudio.apps.mnstreamx.domain.model.CaptionStage
import mnstudio.apps.mnstreamx.domain.model.CaptionStatus
import kotlin.math.abs

/** One continuous speech owner, one MT owner, two waiting utterances. No batch/read-slot delay.
 * Overload stops the experiment instead of discarding dialogue to report a better speed. */
class ContinuousCaptionScheduler(private val textDispatcher: CoroutineDispatcher,
    private val now: () -> Long,
    private val measure: (String, Long, String) -> Unit = CaptionDiagnosticJournal::record,
    private val snapshot: (Metrics) -> Unit = {}) {
    data class Metrics(val audioMs: Long, val attempts: Long, val accepted: Long, val rejected: Long,
        val queueDrops: Long, val resets: Long, val missingMs: Long, val startAgeMs: Long, val endAgeMs: Long,
        val speechMs: Long = 0, val textMs: Long = 0)
    data class Segment(val text: String, val startUs: Long, val endUs: Long)
    interface Voice {
        fun accept(window: AudioWindow, check: () -> Unit, deliver: (Segment) -> Unit)
        fun finish(deliver: (Segment) -> Unit)
    }
    sealed interface Translation {
        data class Accepted(val text: String) : Translation
        data class Rejected(val reason: String) : Translation
    }
    fun interface Text {
        suspend fun translate(text: String, check: () -> Unit): Translation
    }
    private data class Pending(val segment: Segment, val epoch: Long, val queuedAt: Long)

    suspend fun run(input: CaptionAudioInput, voice: Voice, text: Text,
        publish: (CaptionPipelineState) -> Unit) = coroutineScope {
        val scopeContext = currentCoroutineContext()
        val queue = Channel<Pending>(2)
        val lock = Any()
        var epoch = 0L
        var previousEnd: Long? = null
        var cues = emptyList<CaptionCue>()
        var audioMs = 0L; var speechMs = 0L; var textMs = 0L
        var attempts = 0L; var accepted = 0L; var rejected = 0L; var overflow = 0L
        var resets = 0L; var missingMs = 0L; var epochDrops = 0L
        var maxStartAge = 0L; var maxEndAge = 0L
        fun totals() = synchronized(lock) {
            measure("RESIDENT_WORK_TOTAL", 0, "audio_ms=$audioMs,speech_ms=$speechMs,text_ms=$textMs")
            measure("RESIDENT_CUES_TOTAL", 0, "attempts=$attempts,accepted=$accepted,rejected=$rejected,queue_drop=$overflow")
            measure("RESIDENT_FLOW_TOTAL", 0, "reset=$resets,missing_ms=$missingMs,epoch_drop=$epochDrops")
            measure("RESIDENT_AGE_TOTAL", 0, "n=$accepted,start_max_ms=$maxStartAge,end_max_ms=$maxEndAge")
            snapshot(Metrics(audioMs, attempts, accepted, rejected, overflow, resets, missingMs, maxStartAge, maxEndAge,
                speechMs, textMs))
        }
        fun deadline(stage: CaptionStage, elapsed: Long, limit: Long, kind: CaptionDeadlineKind = CaptionDeadlineKind.COMPUTE) {
            if (elapsed > limit) throw CaptionDeadlineException(stage, elapsed, limit, kind)
        }
        fun lag(pending: Pending) {
            val position = input.positionUs
            val mediaAge = if (position == Long.MIN_VALUE) 0 else
                ((position - pending.segment.endUs) / 1000).coerceAtLeast(0)
            val queuedAge = (now() - pending.queuedAt).coerceAtLeast(0)
            deadline(CaptionStage.LAG, maxOf(mediaAge, queuedAge), MAX_LAG_MS,
                if (mediaAge >= queuedAge) CaptionDeadlineKind.MEDIA_AGE else CaptionDeadlineKind.QUEUE_WAIT)
        }
        fun offer(segment: Segment) {
            require(segment.text.isNotBlank() && segment.text.length <= 2000 &&
                segment.startUs >= 0 && segment.endUs >= segment.startUs)
            val pending = synchronized(lock) { Pending(segment, epoch, now()) }
            // A long uninterrupted utterance is not a low-latency result, even if MT is fast.
            deadline(CaptionStage.LAG, (segment.endUs - segment.startUs) / 1000, MAX_UTTERANCE_MS,
                CaptionDeadlineKind.UTTERANCE_LENGTH)
            if (!queue.trySend(pending).isSuccess) {
                synchronized(lock) { overflow++ }; totals()
                throw CaptionDeadlineException(CaptionStage.THROUGHPUT, 3, 2, CaptionDeadlineKind.QUEUE_DEPTH)
            }
        }
        measure("RESIDENT_ROUTE", 0, "mode=continuous")
        publish(CaptionPipelineState(CaptionProgress(CaptionStatus.LISTENING)))
        val translator = launch(textDispatcher) {
            val context = currentCoroutineContext()
            for (pending in queue) {
                if (synchronized(lock) { pending.epoch != epoch }) {
                    synchronized(lock) { epochDrops++ }; totals(); continue
                }
                lag(pending)
                val began = now()
                synchronized(lock) { attempts++ }
                val outcome = try {
                    text.translate(pending.segment.text) {
                        context.ensureActive()
                        deadline(CaptionStage.TRANSLATION, now() - began, TEXT_BUDGET_MS)
                    }
                } finally {
                    synchronized(lock) { textMs += (now() - began).coerceAtLeast(0) }
                    totals()
                }
                context.ensureActive()
                val elapsed = (now() - began).coerceAtLeast(0)
                deadline(CaptionStage.TRANSLATION, elapsed, TEXT_BUDGET_MS)
                synchronized(lock) {
                    if (pending.epoch != epoch) { epochDrops++; totals(); return@synchronized }
                    lag(pending)
                    when (outcome) {
                        is Translation.Rejected -> {
                            require(outcome.reason in setOf("input_limit", "repetition", "no_eos", "no_arabic"))
                            rejected++
                            measure("DIRECT_REJECT", elapsed, "reason=${outcome.reason}")
                        }
                        is Translation.Accepted -> {
                            require(outcome.text.isNotBlank() && outcome.text.length <= 2000)
                            val segment = pending.segment
                            val position = input.positionUs
                            val lead = if (position == Long.MIN_VALUE) 0L else
                                ((segment.startUs - position) / 1000).coerceIn(0, MAX_LAG_MS)
                            val produced = now()
                            val reading = (outcome.text.length * 60L).coerceIn(1500, 5000)
                            val cue = CaptionCue(outcome.text, segment.startUs, segment.endUs, produced,
                                produced + lead + reading)
                            cues = (cues.filter { (it.displayUntilMillis ?: 0) > produced } + cue).takeLast(4)
                            accepted++
                            val age = if (position == Long.MIN_VALUE) 0 else
                                ((position - segment.startUs) / 1000).coerceAtLeast(0)
                            maxStartAge = maxOf(maxStartAge, age)
                            if (position != Long.MIN_VALUE) maxEndAge = maxOf(maxEndAge,
                                ((position - segment.endUs) / 1000).coerceAtLeast(0))
                            measure("RESIDENT_LAG", elapsed, "age_ms=$age,text_ms=$elapsed")
                            publish(CaptionPipelineState(CaptionProgress(CaptionStatus.LISTENING), cue,
                                elapsed, cueSequence = cues))
                        }
                    }
                    totals()
                }
            }
        }
        try {
            input.openContinuous().use { feed ->
                while (true) {
                    val received = withTimeoutOrNull(AUDIO_WAIT_MS) { feed.windows.receiveCatching() }
                        ?: throw CaptionAudioWaitException(AUDIO_WAIT_MS)
                    val window = received.getOrNull()
                    if (window == null) {
                        received.exceptionOrNull()?.let { throw it }
                        break
                    }
                    require(window.startUs >= 0 && window.samples.size in 1..80000)
                    val end = window.startUs + window.samples.size * 1_000_000L / 16000
                    synchronized(lock) {
                        previousEnd?.let { previous ->
                            val gap = abs(window.startUs - previous)
                            if (gap > 100_000) {
                                epoch++; resets++; missingMs += ((window.startUs - previous) / 1000).coerceAtLeast(0)
                                cues = emptyList()
                                publish(CaptionPipelineState(CaptionProgress(CaptionStatus.LISTENING)))
                            }
                        }
                        previousEnd = end
                    }
                    val began = now()
                    try {
                        voice.accept(window, {
                            scopeContext.ensureActive()
                            deadline(CaptionStage.SPEECH, now() - began, SPEECH_BUDGET_MS)
                        }, ::offer)
                        synchronized(lock) { audioMs += window.durationMillis }
                    } finally {
                        synchronized(lock) { speechMs += (now() - began).coerceAtLeast(0) }
                        totals()
                    }
                    yield()
                }
                voice.finish(::offer)
            }
            queue.close()
            translator.join()
        } finally { queue.cancel(); totals() }
    }
    companion object {
        const val MAX_LAG_MS = 4000L
        const val MAX_UTTERANCE_MS = 8000L
        const val TEXT_BUDGET_MS = 12000L
        const val SPEECH_BUDGET_MS = 8000L
        const val AUDIO_WAIT_MS = 12000L
    }
}