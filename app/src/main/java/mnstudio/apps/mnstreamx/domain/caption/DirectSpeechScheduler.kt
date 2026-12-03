package mnstudio.apps.mnstreamx.domain.caption

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.withTimeoutOrNull
import mnstudio.apps.mnstreamx.domain.model.*
import mnstudio.apps.mnstreamx.domain.repository.*

/** A bounded FIFO group; do not merge distinct utterances or wait to fill a batch. */
internal class DirectSpeechWindows(private val source: ReceiveChannel<AudioWindow>) {
    private var pending: AudioWindow? = null

    suspend fun next(maxWindows: Int = 3): List<AudioWindow>? {
        require(maxWindows in 1..DirectGroupPolicy.MAX_WINDOWS)
        val first = pending ?: source.receiveCatching().getOrNull() ?: return null
        pending = null
        val result = mutableListOf(first)
        var samples = first.samples.size.toLong()
        while (result.size < maxWindows) {
            val next = source.tryReceive().getOrNull() ?: break
            if (samples + next.samples.size > maxWindows * 32_000L) {
                pending = next
                break
            }
            result.add(next)
            samples += next.samples.size
        }
        return result
    }
}

/** Serial native ownership: one warm speech group, then one independent text batch.
 * Only the verified direct PL-AR route opts in. Other routes keep their old pipeline.
 */
internal class DirectSpeechScheduler(private val now: () -> Long) {

    suspend fun run(windows: ReceiveChannel<AudioWindow>, input: CaptionAudioInput,
        voice: SpeechEngine, text: CaptionTranslator, device: CaptionDevice,
        active: () -> Boolean, publish: (CaptionPipelineState) -> Unit) {
        val queue = DirectSpeechWindows(windows)
        val continuity = CaptionTranslationContinuity(now)
        val cache = CaptionTranslationCache()
        var timeline = emptyList<CaptionCue>()
        val latency = DirectLatencyPolicy()
        val groupPolicy = DirectGroupPolicy()
        var timedAudioMs = 0L
        var preDroppedMs = 0L
        var groups = 0L
        var audioMs = 0L
        var readyTotal = 0L
        var staleTotal = 0L
        var rejectedTotal = 0L
        var preDropped = 0L
        var completed = 0L
        var wallMs = 0L
        var speechMs = 0L
        var textMs = 0L
        var overflowTotal = 0L
        fun totals() {
            CaptionDiagnosticJournal.record("DIRECT_TOTAL", 0,
                "groups=$groups,audio_ms=$audioMs,ready=$readyTotal,stale=$staleTotal")
            CaptionDiagnosticJournal.record("DIRECT_LOSS_TOTAL", 0,
                "pre=$preDropped,rejected=$rejectedTotal,overflow=$overflowTotal")
            CaptionDiagnosticJournal.record("DIRECT_TIMING_TOTAL", 0,
                "n=$completed,wall_ms=$wallMs,speech_ms=$speechMs,text_ms=$textMs")
            CaptionDiagnosticJournal.record("DIRECT_COVERAGE_TOTAL", 0,
                "timed_ms=$timedAudioMs,pre_drop_ms=$preDroppedMs")
        }
        totals()
        fun state(status: CaptionStatus, timing: CaptionTiming? = null) {
            if (active()) publish(CaptionPipelineState(CaptionProgress(status), timeline.firstOrNull(),
                timing?.totalMillis, timing, ArrayList(timeline)))
        }
        fun checkMemory(stage: String) {
            val check = device.assess(stage)
            if (!check.allowed) throw CaptionMemoryException(check)
        }
        fun end(window: AudioWindow) = window.startUs + window.samples.size * 1_000_000L / 16000
        fun stale(item: TimedSpeech) = latency.expired(item.endUs, input.positionUs)
        input.limitWindow(2000)
        state(CaptionStatus.LISTENING)
        while (active()) {
            currentCoroutineContext().ensureActive()
            delay(continuity.remainingDelayMillis())
            val targetWindows = groupPolicy.windows
            val group = withTimeoutOrNull(12_000) { queue.next(targetWindows) }
            if (group == null) {
                timeline = emptyList()
                state(CaptionStatus.UNAVAILABLE)
                return
            }
            val eligible = group.filter { it.samples.size in 16_000..80_000 }
            val groupAudio = eligible.sumOf { it.durationMillis }
            val forecast = if (targetWindows > 3) groupPolicy.prediction(groupAudio) else latency.predictionMillis
            val usable = if (targetWindows <= 3) eligible.filter { latency.admit(end(it), input.positionUs, forecast) }
                else {
                    // Drop only oldest unfinishable work, then recalculate the smaller workload.
                    val remaining = eligible.toMutableList()
                    while (remaining.isNotEmpty()) {
                        val budget = groupPolicy.prediction(remaining.sumOf { it.durationMillis })
                        val oldest = remaining.first()
                        if (latency.admit(end(oldest), input.positionUs, budget)) break
                        remaining.removeAt(0)
                    }
                    remaining.filter { latency.admit(end(it), input.positionUs,
                        groupPolicy.prediction(remaining.sumOf { w -> w.durationMillis })) }
                }
            if (group.size == targetWindows && usable.size < targetWindows) groupPolicy.admissionLimited()
            preDroppedMs += group.filter { it !in usable }.sumOf { it.durationMillis }
            CaptionDiagnosticJournal.record("DIRECT_GROUP_POLICY", 0,
                "target=$targetWindows,predict_ms=$forecast")
            val dropped = group.count { it.samples.isNotEmpty() } - usable.size
            val predictedDrops = eligible.size - usable.size
            preDropped += dropped
            groups++
            if (predictedDrops > 0) CaptionDiagnosticJournal.record("DIRECT_PREDICT_DROP", 0, "count=$predictedDrops")
            CaptionDiagnosticJournal.record("DIRECT_LATENCY_POLICY", 0,
                "predict_ms=${latency.predictionMillis},lag_ms=${latency.maxLagMillis}")
            totals()
            CaptionDiagnosticJournal.record("DIRECT_SCHEDULE", 0,
                "windows=${group.size},audio_ms=${usable.sumOf { it.durationMillis }},dropped=$dropped")
            if (usable.isEmpty()) continue
            val started = now()
            val recognized = ArrayList<TimedSpeech>()
            try {
                text.releaseWorkingMemory()
                if (voice is GroupedSpeechEngine) {
                    val segments = voice.transcribeGroup(usable) {
                        if (!active()) throw kotlinx.coroutines.CancellationException("Caption stopped")
                        checkMemory(voice.memoryStage)
                    }
                    audioMs += usable.sumOf { it.durationMillis }
                    recognized.addAll(segments.filter { CaptionTextQuality.usable(it.text) })
                    rejectedTotal += segments.size - recognized.size
                    if (segments.isEmpty()) CaptionDiagnosticJournal.record("CAPTION_SKIP", 0, "reason=speech_empty")
                } else {
                    for (window in usable) {
                        currentCoroutineContext().ensureActive()
                        if (!active()) return
                        checkMemory(voice.memoryStage)
                        val result = voice.transcribe(window.samples, "pl", false)
                        audioMs += window.durationMillis
                        if (!result.languageOnly && result.language == "pl" && CaptionTextQuality.usable(result.text)) {
                            val begin = window.startUs + result.startMillis.coerceIn(0, window.durationMillis) * 1000
                            val finish = window.startUs + result.endMillis.coerceIn(0, window.durationMillis) * 1000
                            recognized.add(TimedSpeech(result.text, begin, maxOf(begin, finish)))
                        } else CaptionDiagnosticJournal.record("CAPTION_SKIP", 0, "reason=speech_empty")
                    }
                }
            } catch (error: CaptionDeadlineException) {
                if (error.stage != CaptionStage.SPEECH) throw error
                voice.recoverAfterDeadline()
                CaptionDiagnosticJournal.record("CAPTION_FAILURE", error.elapsedMillis, "stage=SPEECH,type=deadline")
                state(CaptionStatus.ADAPTING)
            } finally {
                // On ARM32 never hold Vosk while opening ONNX, including silence/deadlines.
                voice.releaseWorkingMemory()
            }
            currentCoroutineContext().ensureActive()
            if (!active()) return
            val speechEnded = now()
            val fresh = recognized.filterNot {
                val reserve = if (cache.get(it.text) == null) latency.translationPredictionMillis else 0L
                latency.expired(it.endUs, input.positionUs, reserve)
            }
            val staleBefore = recognized.size - fresh.size
            repeat(staleBefore) { CaptionDiagnosticJournal.record("CAPTION_SKIP", 0, "reason=stale_or_oversize") }
            if (fresh.isEmpty()) {
                staleTotal += staleBefore
                totals()
                continue
            }
            val output = MutableList(fresh.size) { "" }
            val missing = fresh.indices.filter { index ->
                val cached = cache.get(fresh[index].text)
                if (cached != null) output[index] = cached
                cached == null
            }
            val translationStarted = now()
            try {
                if (missing.isNotEmpty()) {
                    for (batch in missing.chunked(3)) {
                        currentCoroutineContext().ensureActive()
                        if (!active()) return
                        val slots = batch.filterNot { stale(fresh[it]) }
                        if (slots.isEmpty()) continue
                        val translated = text.translateBatch(slots.map { fresh[it].text })
                        check(translated.size == slots.size) { "Invalid direct output count" }
                        slots.forEachIndexed { index, slot ->
                            output[slot] = translated[index]
                            if (CaptionTextQuality.usable(output[slot])) cache.remember(fresh[slot].text, output[slot])
                        }
                    }
                }
                continuity.success()
            } catch (error: CaptionDeadlineException) {
                if (error.stage != CaptionStage.TRANSLATION) throw error
                CaptionDiagnosticJournal.record("CAPTION_FAILURE", error.elapsedMillis, "stage=TRANSLATION,type=deadline")
                continuity.deadline()
                state(CaptionStatus.TRANSLATION_DELAYED)
            } finally {
                text.releaseWorkingMemory()
            }
            currentCoroutineContext().ensureActive()
            if (!active()) return
            val finished = now()
            val timing = CaptionTiming(usable.sumOf { it.durationMillis },
                (speechEnded - started).coerceAtLeast(0), (finished - translationStarted).coerceAtLeast(0),
                (translationStarted - speechEnded).coerceAtLeast(0), (finished - started).coerceAtLeast(0))
            CaptionDiagnosticJournal.record("CAPTION_LATENCY", timing.totalMillis,
                "audio_ms=${timing.audioMillis},speech_ms=${timing.speechMillis},text_ms=${timing.translationMillis}")
            completed++
            timedAudioMs += timing.audioMillis
            wallMs += timing.totalMillis
            speechMs += timing.speechMillis
            textMs += timing.translationMillis
            var staleCount = staleBefore
            val cues = fresh.mapIndexedNotNull { index, item ->
                if (stale(item)) {
                    staleCount++
                    CaptionDiagnosticJournal.record("CAPTION_SKIP", timing.totalMillis, "reason=stale_after_decode")
                    return@mapIndexedNotNull null
                }
                if (!CaptionTextQuality.usable(output[index])) {
                    rejectedTotal++
                    CaptionDiagnosticJournal.record("CAPTION_SKIP", 0, "reason=translated_empty")
                    return@mapIndexedNotNull null
                }
                CaptionCue(output[index].trim(), item.startUs, item.endUs, finished)
            }
            val scheduled = DirectCueTimeline.append(timeline, cues, finished)
            timeline = scheduled.cues
            readyTotal += cues.size - scheduled.overflow
            staleTotal += staleCount
            overflowTotal += scheduled.overflow
            totals()
            CaptionDiagnosticJournal.record("DIRECT_CUES", 0,
                "ready=${cues.size},stale=$staleCount,overflow=${scheduled.overflow}")
            if (cues.isNotEmpty()) state(CaptionStatus.LISTENING, timing)
            latency.observe(timing.totalMillis, timing.translationMillis)
            groupPolicy.observe(timing.audioMillis, timing.totalMillis,
                usable.size == targetWindows && timing.audioMillis >= targetWindows * 1_800L,
                cues.isNotEmpty() && staleCount == 0 && scheduled.overflow == 0)
        }
    }
}

/** Publish one serializable snapshot; StateFlow cannot conflate individual subtitles. */
internal object DirectCueTimeline {
    private const val CAPACITY = 6
    private const val READ_MS = 2500L
    data class Result(val cues: List<CaptionCue>, val overflow: Int)

    fun append(old: List<CaptionCue>, incoming: List<CaptionCue>, now: Long): Result {
        // Keep only the most recent due cue and queued future ones.
        val due = old.lastOrNull { it.producedAtMillis <= now && now - it.producedAtMillis < 6500 }
        val pending = old.filter { it.producedAtMillis > now }
        val kept = listOfNotNull(due) + pending
        val room = (CAPACITY - kept.size).coerceAtLeast(0)
        var next = maxOf(now, (kept.lastOrNull()?.producedAtMillis ?: (now - READ_MS)) + READ_MS)
        val result = ArrayList(kept)
        incoming.take(room).forEach { cue ->
            result.add(cue.copy(producedAtMillis = next))
            next += READ_MS
        }
        return Result(result, (incoming.size - room).coerceAtLeast(0))
    }
}