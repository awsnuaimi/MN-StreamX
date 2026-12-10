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
        return collect(first, maxWindows)
    }

    fun nextReady(maxWindows: Int): List<AudioWindow>? {
        require(maxWindows in 1..DirectGroupPolicy.MAX_WINDOWS)
        val first = pending ?: source.tryReceive().getOrNull() ?: return null
        pending = null
        return collect(first, maxWindows)
    }

    private fun collect(first: AudioWindow, maxWindows: Int): List<AudioWindow> {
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

    data class Refreshed(val windows: List<AudioWindow>, val replaced: List<AudioWindow>)

    /** Replace the oldest window with ready newer audio until the caller's
     * admission/freshness condition holds. Never wait or exceed the pull budget. */
    fun refresh(group: List<AudioWindow>, maxPulls: Int = CaptionAudioBuffer.DIRECT_CAPACITY,
        canFinish: (List<AudioWindow>) -> Boolean): Refreshed {
        require(maxPulls in 0..CaptionAudioBuffer.DIRECT_CAPACITY)
        if (group.isEmpty() || pending != null) return Refreshed(group, emptyList())
        val kept = group.toMutableList()
        val replaced = ArrayList<AudioWindow>()
        repeat(maxPulls) {
            if (canFinish(kept)) return Refreshed(kept, replaced)
            val next = source.tryReceive().getOrNull() ?: return Refreshed(kept, replaced)
            if (next.startUs < kept.last().startUs || next.samples.size !in 16_000..80_000 ||
                kept.drop(1).sumOf { it.samples.size.toLong() } + next.samples.size > kept.size * 32_000L) {
                pending = next
                return Refreshed(kept, replaced)
            }
            replaced.add(kept.removeAt(0))
            kept.add(next)
        }
        return Refreshed(kept, replaced)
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
        val groupMeasurements = DirectGroupMeasurements()
        val freshness = DirectFreshnessPolicy()
        val adaptive = DirectAdaptiveBudget()
        var freshGroups = 0L
        var freshWindows = 0L
        var freshAudioMs = 0L
        var timedAudioMs = 0L
        var preDroppedMs = 0L
        var speechBudgetDrops = 0L
        var textBudgetTotal = 0L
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
        var voskGroups = 0L
        var voskAudioMs = 0L
        var voskDecodeMs = 0L
        var voskSetupMs = 0L
        var warmGroups = 0L
        var speechOnlyGroups = 0L
        var speechResident = false
        var targetFour = 0L
        var targetSix = 0L
        var fullThree = 0L
        var fullFour = 0L
        var fullSix = 0L
        fun releaseSpeech() {
            speechResident = false
            voice.releaseWorkingMemory()
        }
        fun totals() {
            CaptionDiagnosticJournal.record("DIRECT_TOTAL", 0,
                "groups=$groups,audio_ms=$audioMs,ready=$readyTotal,stale=$staleTotal")
            CaptionDiagnosticJournal.record("DIRECT_LOSS_TOTAL", 0,
                "pre=$preDropped,rejected=$rejectedTotal,overflow=$overflowTotal")
            CaptionDiagnosticJournal.record("DIRECT_TIMING_TOTAL", 0,
                "n=$completed,wall_ms=$wallMs,speech_ms=$speechMs,text_ms=$textMs")
            CaptionDiagnosticJournal.record("DIRECT_COVERAGE_TOTAL", 0,
                "timed_ms=$timedAudioMs,pre_drop_ms=$preDroppedMs")
            CaptionDiagnosticJournal.record("DIRECT_VOSK_TOTAL", 0,
                "n=$voskGroups,audio_ms=$voskAudioMs,decode_ms=$voskDecodeMs,setup_ms=$voskSetupMs")
            CaptionDiagnosticJournal.record("DIRECT_WARM_TOTAL", 0,
                "warm=$warmGroups,speech_only=$speechOnlyGroups")
            CaptionDiagnosticJournal.record("DIRECT_TRIAL_TOTAL", 0,
                "target4=$targetFour,target6=$targetSix,full3=$fullThree,full4=$fullFour,full6=$fullSix")
            groupMeasurements.record()
            CaptionDiagnosticJournal.record("DIRECT_BUDGET_TOTAL", 0,
                "speech_drop=$speechBudgetDrops,text_drop=$textBudgetTotal")
            CaptionDiagnosticJournal.record("DIRECT_FRESH_TOTAL", 0,
                "groups=$freshGroups,windows=$freshWindows,audio_ms=$freshAudioMs")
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
        try {
            while (active()) {
                currentCoroutineContext().ensureActive()
                val wait = continuity.remainingDelayMillis()
                if (wait > 0 && speechResident) releaseSpeech()
                delay(wait)
                val targetWindows = groupPolicy.windows
                // Keep Vosk warm only for immediately following speech-only/cache-hit
                // groups; release it before waiting for future audio or any ONNX inference.
                val immediate = if (speechResident) queue.nextReady(targetWindows) else null
                if (immediate == null && speechResident) releaseSpeech()
                val initial = immediate ?: withTimeoutOrNull(12_000) { queue.next(targetWindows) }
                val deadlineRefresh = if (initial != null && targetWindows > 3 && initial.size == targetWindows) {
                    queue.refresh(initial) { candidate ->
                        latency.admit(end(candidate.first()), input.positionUs,
                            groupPolicy.prediction(candidate.sumOf { it.durationMillis }))
                    }
                } else DirectSpeechWindows.Refreshed(initial.orEmpty(), emptyList())
                val latest = if (initial != null && freshness.overloaded) {
                    queue.refresh(deadlineRefresh.windows,
                        CaptionAudioBuffer.DIRECT_CAPACITY - deadlineRefresh.replaced.size) { candidate ->
                        freshness.freshEnough(candidate.last(), input.positionUs)
                    }
                } else DirectSpeechWindows.Refreshed(deadlineRefresh.windows, emptyList())
                if (latest.replaced.isNotEmpty()) {
                    val skippedMs = latest.replaced.sumOf { it.durationMillis }
                    freshGroups++
                    freshWindows += latest.replaced.size
                    freshAudioMs += skippedMs
                    CaptionDiagnosticJournal.record("DIRECT_FRESH_DROP", 0,
                        "count=${latest.replaced.size},audio_ms=$skippedMs")
                }
                val refreshed = DirectSpeechWindows.Refreshed(latest.windows,
                    deadlineRefresh.replaced + latest.replaced)
                val group = if (initial == null) null else refreshed.windows
                if (group == null) {
                    timeline = emptyList()
                    state(CaptionStatus.UNAVAILABLE)
                    return
                }
                if (targetWindows == 4) targetFour++
                if (targetWindows == 6) targetSix++
                val valid = group.filter { it.samples.size in 16_000..80_000 }
                val eligible = adaptive.fitSpeech(valid, { it.durationMillis }) { oldest, cost ->
                    latency.admit(end(oldest), input.positionUs, cost)
                }
                if (eligible.size < valid.size) {
                    speechBudgetDrops += valid.size - eligible.size
                    CaptionDiagnosticJournal.record("DIRECT_SPEECH_BUDGET", 0,
                        "kept=${eligible.size},dropped=${valid.size - eligible.size}")
                }
                val groupAudio = eligible.sumOf { it.durationMillis }
                val fallbackForecast = if (targetWindows > 3) groupPolicy.prediction(groupAudio) else latency.predictionMillis
                // One-window probes retain the original admission forecast if the
                // adaptive estimate would otherwise permanently starve the learner.
                val forecast = adaptive.forecast(groupAudio, fallbackForecast).let { predicted ->
                    if (eligible.size == 1 && !latency.admit(end(eligible.first()), input.positionUs, predicted))
                        fallbackForecast else predicted
                }
                val usable = if (targetWindows <= 3 || eligible.size <= 1) eligible.filter { latency.admit(end(it), input.positionUs, forecast) }
                    else {
                        // Drop only oldest unfinishable work, then recalculate the smaller workload.
                        val remaining = eligible.toMutableList()
                        while (remaining.isNotEmpty()) {
                            val duration = remaining.sumOf { it.durationMillis }
                            val budget = adaptive.forecast(duration, groupPolicy.prediction(duration))
                            val oldest = remaining.first()
                            if (latency.admit(end(oldest), input.positionUs, budget)) break
                            remaining.removeAt(0)
                        }
                        remaining.filter { latency.admit(end(it), input.positionUs,
                            adaptive.forecast(remaining.sumOf { w -> w.durationMillis },
                                groupPolicy.prediction(remaining.sumOf { w -> w.durationMillis }))) }
                    }
                if (group.size == targetWindows && usable.size < targetWindows) groupPolicy.admissionLimited()
                preDroppedMs += refreshed.replaced.sumOf { it.durationMillis } +
                    group.filter { it !in usable }.sumOf { it.durationMillis }
                CaptionDiagnosticJournal.record("DIRECT_GROUP_POLICY", 0,
                    "target=$targetWindows,predict_ms=$forecast")
                val dropped = refreshed.replaced.size + group.count { it.samples.isNotEmpty() } - usable.size
                val predictedDrops = deadlineRefresh.replaced.size + valid.size - usable.size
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
                var speechCompleted = false
                try {
                    text.releaseWorkingMemory()
                    if (voice is GroupedSpeechEngine) {
                        val wasWarm = speechResident
                        val segments = voice.transcribeGroup(usable) {
                            if (!active()) throw kotlinx.coroutines.CancellationException("Caption stopped")
                            checkMemory(voice.memoryStage)
                        }
                        speechResident = voice.hasResidentWorkingMemory
                        if (wasWarm) warmGroups++
                        voice.lastGroupDecodeMillis?.let { decode ->
                            voskGroups++
                            voskAudioMs += usable.sumOf { it.durationMillis }
                            voskDecodeMs += decode
                            // Setup only: native close/trim may occur later in this group.
                            voskSetupMs += voice.lastGroupFixedMillis ?: 0L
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
                    speechCompleted = true
                } catch (error: CaptionDeadlineException) {
                    if (error.stage != CaptionStage.SPEECH) throw error
                    speechResident = false
                    voice.recoverAfterDeadline()
                    CaptionDiagnosticJournal.record("CAPTION_FAILURE", error.elapsedMillis, "stage=SPEECH,type=deadline")
                    state(CaptionStatus.ADAPTING)
                } finally {
                    // A failed speech stage must never leave native state resident.
                    // Non-grouped engines keep the original unconditional handoff.
                    if (!speechCompleted || voice !is GroupedSpeechEngine) releaseSpeech()
                }
                currentCoroutineContext().ensureActive()
                if (!active()) return
                val ageEligible = recognized.filterNot {
                    val reserve = if (cache.get(it.text) == null)
                        maxOf(latency.translationPredictionMillis, adaptive.textReserveMillis) else 0L
                    latency.expired(it.endUs, input.positionUs, reserve)
                }
                val staleBefore = recognized.size - ageEligible.size
                val fresh = adaptive.fitText(ageEligible) { cache.get(it.text) != null }
                val textBudgetDrops = ageEligible.size - fresh.size
                if (textBudgetDrops > 0) {
                    rejectedTotal += textBudgetDrops
                    textBudgetTotal += textBudgetDrops
                    CaptionDiagnosticJournal.record("DIRECT_TEXT_BUDGET", 0,
                        "kept=${fresh.size},dropped=$textBudgetDrops")
                }
                repeat(staleBefore) { CaptionDiagnosticJournal.record("CAPTION_SKIP", 0, "reason=stale_or_oversize") }
                if (fresh.isEmpty()) {
                    if (speechCompleted) speechOnlyGroups++
                    if (speechCompleted) freshness.observe(usable.sumOf { it.durationMillis },
                        (now() - started).coerceAtLeast(0))
                    staleTotal += staleBefore
                    totals()
                    continue
                }
                val output = MutableList<String?>(fresh.size) { null }
                val missing = fresh.indices.filter { index ->
                    val cached = cache.get(fresh[index].text)
                    if (cached != null) output[index] = cached
                    cached == null
                }
                // Only cached text or silence may coexist with a loaded Vosk model.
                // No ONNX graph is opened until Vosk has been closed and trimmed.
                if (missing.isNotEmpty() && speechResident) releaseSpeech()
                if (missing.isEmpty() && speechCompleted) speechOnlyGroups++
                val speechEnded = now()
                val translationStarted = now()
                val progressive = text as? ProgressiveCaptionTranslator
                val coroutine = currentCoroutineContext()
                var cursor = 0
                var staleCount = staleBefore
                var cueCount = 0
                var overflow = 0
                var accepted = 0
                var translationCompleted = false
                var requested = 0
                fun flush(final: Boolean, publishNow: Boolean) {
                    coroutine.ensureActive()
                    if (!active()) throw kotlinx.coroutines.CancellationException("Caption stopped")
                    val at = now()
                    val cues = ArrayList<CaptionCue>()
                    while (cursor < fresh.size) {
                        val item = fresh[cursor]
                        val value = output[cursor]
                        if (value == null && !final && !stale(item)) break
                        cursor++
                        if (stale(item)) {
                            staleCount++
                            CaptionDiagnosticJournal.record("CAPTION_SKIP", (at - started).coerceAtLeast(0),
                                "reason=stale_after_decode")
                        } else if (value == null || !CaptionTextQuality.usable(value)) {
                            rejectedTotal++
                            CaptionDiagnosticJournal.record("CAPTION_SKIP", 0, "reason=translated_empty")
                        } else cues.add(CaptionCue(value.trim(), item.startUs, item.endUs, at))
                    }
                    if (cues.isEmpty()) return
                    val scheduled = DirectCueTimeline.append(timeline, cues, at)
                    timeline = scheduled.cues
                    cueCount += cues.size
                    overflow += scheduled.overflow
                    accepted += cues.size - scheduled.overflow
                    if (cues.size > scheduled.overflow && input.positionUs != Long.MIN_VALUE) {
                        val oldest = cues.take(cues.size - scheduled.overflow)
                            .maxOf { latency.ageMillis(it.endUs, input.positionUs).coerceAtMost(600_000L) }
                        val queued = timeline.maxOf { (it.producedAtMillis - at).coerceIn(0, 600_000L) }
                        CaptionDiagnosticJournal.record("DIRECT_CUE_AGE", 0, "oldest_ms=$oldest,queue_ms=$queued")
                    }
                    if (publishNow && cues.size > scheduled.overflow) state(CaptionStatus.LISTENING)
                }
                fun accept(slot: Int, value: String) {
                    coroutine.ensureActive()
                    if (!active()) throw kotlinx.coroutines.CancellationException("Caption stopped")
                    check(output[slot] == null) { "Duplicate direct output" }
                    output[slot] = value
                    if (!stale(fresh[slot]) && CaptionTextQuality.usable(value)) cache.remember(fresh[slot].text, value)
                    if (progressive != null) flush(final = false, publishNow = true)
                }
                try {
                    if (progressive != null && missing.isNotEmpty()) flush(final = false, publishNow = true)
                    if (missing.isNotEmpty()) {
                        for (batch in missing.chunked(3)) {
                            currentCoroutineContext().ensureActive()
                            if (!active()) return
                            val slots = batch.filterNot { stale(fresh[it]) }
                            if (slots.isEmpty()) continue
                            val inputs = slots.map { fresh[it].text }
                            requested += inputs.size
                            if (progressive != null) {
                                progressive.translateProgressively(inputs) { index, value ->
                                    check(index in slots.indices) { "Invalid direct output index" }
                                    accept(slots[index], value)
                                }
                                check(slots.all { output[it] != null }) { "Invalid direct output count" }
                            } else {
                                val translated = text.translateBatch(inputs)
                                check(translated.size == slots.size) { "Invalid direct output count" }
                                slots.forEachIndexed { index, slot -> accept(slot, translated[index]) }
                            }
                        }
                    }
                    continuity.success()
                    translationCompleted = true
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
                freshness.observe(timing.audioMillis, timing.totalMillis)
                if (usable.size == 3 && timing.audioMillis >= 5_400L) fullThree++
                if (usable.size == 4 && timing.audioMillis >= 7_200L) fullFour++
                if (usable.size == 6 && timing.audioMillis >= 10_800L) fullSix++
                timedAudioMs += timing.audioMillis
                wallMs += timing.totalMillis
                speechMs += timing.speechMillis
                textMs += timing.translationMillis
                // Resolve pending slots after a normal return or translation deadline.
                // The cursor prevents already-published results from being appended again.
                flush(final = true, publishNow = false)
                groupMeasurements.observe(usable.size, timing.audioMillis, timing.totalMillis, accepted)
                readyTotal += accepted
                staleTotal += staleCount
                overflowTotal += overflow
                totals()
                CaptionDiagnosticJournal.record("DIRECT_CUES", 0,
                    "ready=$cueCount,stale=$staleCount,overflow=$overflow")
                if (cueCount > 0) state(CaptionStatus.LISTENING, timing)
                if (requested > 0) {
                    latency.observe(timing.totalMillis, timing.translationMillis)
                    (voice as? GroupedSpeechEngine)?.lastGroupDecodeMillis?.let { decode ->
                        adaptive.observe(timing.audioMillis, decode, timing.speechMillis,
                            timing.translationMillis, requested, translationCompleted)
                    }
                }
                // Compare like-for-like cycles. Cache-only groups do not predict ONNX cost.
                if (requested > 0) groupPolicy.observe(timing.audioMillis, timing.totalMillis,
                    usable.size == targetWindows && timing.audioMillis >= targetWindows * 1_800L,
                    translationCompleted && cueCount > 0 && staleCount == 0 && overflow == 0 && textBudgetDrops == 0,
                    (voice as? GroupedSpeechEngine)?.lastGroupFixedMillis)
            }
        } finally {
            if (speechResident) releaseSpeech()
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
