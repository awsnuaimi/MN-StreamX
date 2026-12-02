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

    suspend fun next(): List<AudioWindow>? {
        val first = pending ?: source.receiveCatching().getOrNull() ?: return null
        pending = null
        val result = mutableListOf(first)
        var samples = first.samples.size.toLong()
        while (result.size < 3) {
            val next = source.tryReceive().getOrNull() ?: break
            if (samples + next.samples.size > 96_000L) {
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
    private data class Recognized(val window: AudioWindow, val speech: SpeechText)

    suspend fun run(windows: ReceiveChannel<AudioWindow>, input: CaptionAudioInput,
        voice: SpeechEngine, text: CaptionTranslator, device: CaptionDevice,
        active: () -> Boolean, publish: (CaptionPipelineState) -> Unit) {
        val queue = DirectSpeechWindows(windows)
        val continuity = CaptionTranslationContinuity(now)
        val cache = CaptionTranslationCache()
        var timeline = emptyList<CaptionCue>()
        fun state(status: CaptionStatus, timing: CaptionTiming? = null) {
            if (active()) publish(CaptionPipelineState(CaptionProgress(status), timeline.firstOrNull(),
                timing?.totalMillis, timing, ArrayList(timeline)))
        }
        fun checkMemory(stage: String) {
            val check = device.assess(stage)
            if (!check.allowed) throw CaptionMemoryException(check)
        }
        fun stale(window: AudioWindow) = CaptionPresentation.tooOld(window, input.positionUs,
            CaptionPresentation.MAX_WINDOW_LAG_MS)
        input.limitWindow(2000)
        state(CaptionStatus.LISTENING)
        while (active()) {
            currentCoroutineContext().ensureActive()
            delay(continuity.remainingDelayMillis())
            val group = withTimeoutOrNull(12_000) { queue.next() }
            if (group == null) {
                timeline = emptyList()
                state(CaptionStatus.UNAVAILABLE)
                return
            }
            val usable = group.filter { it.samples.size in 16_000..80_000 && !stale(it) }
            val dropped = group.count { it.samples.isNotEmpty() } - usable.size
            CaptionDiagnosticJournal.record("DIRECT_SCHEDULE", 0,
                "windows=${group.size},audio_ms=${usable.sumOf { it.durationMillis }},dropped=$dropped")
            if (usable.isEmpty()) continue
            val started = now()
            val recognized = ArrayList<Recognized>()
            try {
                text.releaseWorkingMemory()
                for (window in usable) {
                    currentCoroutineContext().ensureActive()
                    if (!active()) return
                    if (stale(window)) {
                        CaptionDiagnosticJournal.record("CAPTION_SKIP", 0, "reason=stale_or_oversize")
                        continue
                    }
                    checkMemory(voice.memoryStage)
                    val result = voice.transcribe(window.samples, "pl", false)
                    if (!result.languageOnly && result.language == "pl" && CaptionTextQuality.usable(result.text)) {
                        recognized.add(Recognized(window, result))
                    } else CaptionDiagnosticJournal.record("CAPTION_SKIP", 0, "reason=speech_empty")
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
            val fresh = recognized.filterNot { stale(it.window) }
            val staleBefore = recognized.size - fresh.size
            repeat(staleBefore) { CaptionDiagnosticJournal.record("CAPTION_SKIP", 0, "reason=stale_or_oversize") }
            if (fresh.isEmpty()) continue
            val output = MutableList(fresh.size) { "" }
            val missing = fresh.indices.filter { index ->
                val cached = cache.get(fresh[index].speech.text)
                if (cached != null) output[index] = cached
                cached == null
            }
            val translationStarted = now()
            try {
                if (missing.isNotEmpty()) {
                    val translated = text.translateBatch(missing.map { fresh[it].speech.text })
                    check(translated.size == missing.size) { "Invalid direct output count" }
                    missing.forEachIndexed { index, slot ->
                        output[slot] = translated[index]
                        if (CaptionTextQuality.usable(output[slot])) cache.remember(fresh[slot].speech.text, output[slot])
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
            var staleCount = staleBefore
            val cues = fresh.mapIndexedNotNull { index, item ->
                if (stale(item.window)) {
                    staleCount++
                    CaptionDiagnosticJournal.record("CAPTION_SKIP", timing.totalMillis, "reason=stale_after_decode")
                    return@mapIndexedNotNull null
                }
                if (!CaptionTextQuality.usable(output[index])) {
                    CaptionDiagnosticJournal.record("CAPTION_SKIP", 0, "reason=translated_empty")
                    return@mapIndexedNotNull null
                }
                val begin = item.window.startUs + item.speech.startMillis.coerceIn(0, item.window.durationMillis) * 1000
                val end = item.window.startUs + item.speech.endMillis.coerceIn(0, item.window.durationMillis) * 1000
                CaptionCue(output[index].trim(), begin, maxOf(begin, end), finished)
            }
            val scheduled = DirectCueTimeline.append(timeline, cues, finished)
            timeline = scheduled.cues
            CaptionDiagnosticJournal.record("DIRECT_CUES", 0,
                "ready=${cues.size},stale=$staleCount,overflow=${scheduled.overflow}")
            if (cues.isNotEmpty()) state(CaptionStatus.LISTENING, timing)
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