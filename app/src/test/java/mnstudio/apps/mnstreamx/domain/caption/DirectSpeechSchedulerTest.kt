package mnstudio.apps.mnstreamx.domain.caption

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mnstudio.apps.mnstreamx.domain.model.*
import mnstudio.apps.mnstreamx.domain.repository.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream

class DirectSpeechSchedulerTest {
    @Test fun baseGroupRefreshHasABoundedBudgetAndAccountsForEveryWindow() = runBlocking {
        val channel = Channel<AudioWindow>(8)
        val all = (0..7).map { window(it * 2_000_000L) }
        all.forEach { channel.send(it) }; channel.close()
        val queue = DirectSpeechWindows(channel)
        val first = checkNotNull(queue.next(3))
        val result = queue.refresh(first, maxPulls = 2) { false }
        check(result.replaced == all.take(2))
        check(result.windows == all.subList(2, 5))
        val remaining = checkNotNull(queue.nextReady(3))
        check(result.replaced + result.windows + remaining == all)
        check(queue.nextReady(3) == null)
    }

    @Test fun refreshWithNoReadyReplacementPreservesItsInputWithoutWaiting() = runBlocking {
        val channel = Channel<AudioWindow>(1)
        val input = window(0)
        channel.send(input)
        val queue = DirectSpeechWindows(channel)
        val result = queue.refresh(checkNotNull(queue.next(3))) { false }
        check(result.windows == listOf(input) && result.replaced.isEmpty())
        channel.cancel()
    }

    @Test fun measuredOverloadRefreshesBaseGroupsAndSeparatesFreshnessFromDeadlineDrops() = runBlocking {
        CaptionDiagnosticJournal.clear()
        val channel = Channel<AudioWindow>(8)
        repeat(3) { channel.send(window(it * 2_000_000L)) }
        var clock = 0L
        var position = 6_000_000L
        var running = true
        var completed = 0
        val selected = mutableListOf<List<Long>>()
        val voice = object : SpeechEngine, GroupedSpeechEngine {
            override suspend fun transcribe(samples: FloatArray, language: String): SpeechText = error("Grouped only")
            override suspend fun transcribeGroup(windows: List<AudioWindow>, beforeWindow: () -> Unit): List<TimedSpeech> {
                beforeWindow()
                selected.add(windows.map { it.startUs })
                if (selected.size == 1) {
                    repeat(8) { channel.send(window(6_000_000 + it * 2_000_000L)) }
                    channel.close()
                    position = 22_000_000
                }
                clock += 9000
                return listOf(TimedSpeech("tekst${selected.size}", windows.first().startUs,
                    windows.last().startUs + 2_000_000))
            }
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val translator = object : CaptionTranslator {
            override suspend fun prepare(target: String, progress: (Int) -> Unit) = Unit
            override suspend fun translate(text: String): String { clock += 6000; return "ترجمة $text" }
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val input = object : CaptionAudioInput {
            override val positionUs get() = position
            override fun open() = error("Already open")
        }
        try {
            DirectSpeechScheduler { clock }.run(channel, input, voice, translator,
                CaptionDevice { true }, { running }, { state ->
                    if (state.timing != null && ++completed == 2) running = false
                })
            check(selected == listOf(listOf(0L, 2_000_000L, 4_000_000L),
                listOf(14_000_000L, 16_000_000L, 18_000_000L)))
            check(CaptionDiagnosticJournal.summaries().contains(
                "DIRECT_FRESH_TOTAL | 0 ms | groups=1,windows=4,audio_ms=8000"))
            check(CaptionDiagnosticJournal.snapshot().none { it.startsWith("DIRECT_PREDICT_DROP |") })
            check(channel.tryReceive().getOrNull()?.startUs == 20_000_000L)
        } finally { channel.cancel(); CaptionDiagnosticJournal.clear() }
    }
    @Test fun rejectedTranslationIsNotCachedAndDoesNotHideTheNextValidResult() = runBlocking {
        val channel = Channel<AudioWindow>(6)
        repeat(6) { channel.send(window(it * 2_000_000L)) }; channel.close()
        var groups = 0
        var translations = 0
        val published = mutableListOf<CaptionPipelineState>()
        val voice = object : SpeechEngine, GroupedSpeechEngine {
            override suspend fun transcribe(samples: FloatArray, language: String): SpeechText = error("Grouped only")
            override suspend fun transcribeGroup(windows: List<AudioWindow>, beforeWindow: () -> Unit): List<TimedSpeech> {
                beforeWindow()
                groups++
                return listOf(TimedSpeech("powtórzone zdanie", windows.first().startUs,
                    windows.last().startUs + 2_000_000))
            }
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val translator = object : CaptionTranslator {
            override suspend fun prepare(target: String, progress: (Int) -> Unit) = Unit
            override suspend fun translate(text: String): String = if (++translations == 1) "" else "نتيجة صالحة"
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val input = object : CaptionAudioInput {
            override val positionUs = 12_000_000L
            override fun open() = error("Already open")
        }
        DirectSpeechScheduler { 1000L }.run(channel, input, voice, translator,
            CaptionDevice { true }, { true }, published::add)
        check(groups == 2 && translations == 2)
        check(published.flatMap { it.cueSequence }.map { it.text } == listOf("نتيجة صالحة"))
    }
    @Test fun inputGateWithoutNativeStateDoesNotCountAsAWarmModel() = runBlocking {
        CaptionDiagnosticJournal.clear()
        val channel = Channel<AudioWindow>(6)
        repeat(6) { channel.send(window(it * 2_000_000L)) }; channel.close()
        var held = false
        var groups = 0
        var releases = 0
        val voice = object : SpeechEngine, GroupedSpeechEngine {
            override val hasResidentWorkingMemory get() = held
            override suspend fun transcribe(samples: FloatArray, language: String): SpeechText = error("Grouped only")
            override suspend fun transcribeGroup(windows: List<AudioWindow>, beforeWindow: () -> Unit): List<TimedSpeech> {
                if (++groups == 1) return emptyList()
                beforeWindow()
                held = true
                return listOf(TimedSpeech("dzień dobry", 6_000_000, 12_000_000))
            }
            override fun releaseWorkingMemory() { check(held); held = false; releases++ }
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val translator = object : CaptionTranslator {
            override suspend fun prepare(target: String, progress: (Int) -> Unit) = Unit
            override suspend fun translate(text: String): String { check(!held); return "صباح الخير" }
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val input = object : CaptionAudioInput {
            override val positionUs = 12_000_000L
            override fun open() = error("Already open")
        }
        try {
            DirectSpeechScheduler { 1000L }.run(channel, input, voice, translator,
                CaptionDevice { true }, { true }, {})
            check(groups == 2 && releases == 1 && !held)
            check(CaptionDiagnosticJournal.summaries().any { it.endsWith("warm=0,speech_only=1") })
            check(CaptionDiagnosticJournal.snapshot().contains("DIRECT_CUE_AGE | 0 ms | oldest_ms=0,queue_ms=0"))
        } finally { CaptionDiagnosticJournal.clear() }
    }
    private fun window(start: Long, millis: Int = 2000) = AudioWindow(FloatArray(millis * 16), start)

    @Test fun noWaitForFutureAudio() = runBlocking {
        val channel = Channel<AudioWindow>(6)
        val first = window(0)
        channel.send(first)
        check(withTimeout(1000) { DirectSpeechWindows(channel).next() } == listOf(first))
        channel.cancel()
    }

    @Test fun independentWindowsKeepOrderAndAreBounded() = runBlocking {
        val channel = Channel<AudioWindow>(6)
        val values = (0..3).map { window(it * 2_000_000L) }
        values.forEach { channel.send(it) }
        channel.close()
        val groups = DirectSpeechWindows(channel)
        check(groups.next() == values.take(3))
        check(groups.next() == values.drop(3))
        check(groups.next() == null)
    }

    @Test fun oversizedCombinedGroupKeepsPendingWindow() = runBlocking {
        val channel = Channel<AudioWindow>(6)
        val a = window(0, 4000)
        val b = window(4_000_000, 4000)
        channel.send(a); channel.send(b); channel.close()
        val groups = DirectSpeechWindows(channel)
        check(groups.next() == listOf(a))
        check(groups.next() == listOf(b))
        check(groups.next() == null)
    }

    @Test fun timelineMakesEveryScheduledCueReadableInOrder() {
        val cues = (0..2).map { CaptionCue("cue$it", 0, 0, 1000) }
        val timeline = DirectCueTimeline.append(emptyList(), cues, 1000)
        check(timeline.overflow == 0)
        check(CaptionPresentation.visibleSequence(timeline.cues, 0, 1000) == "cue0")
        check(CaptionPresentation.visibleSequence(timeline.cues, 0, 3500) == "cue1")
        check(CaptionPresentation.visibleSequence(timeline.cues, 0, 6000) == "cue2")
        check(CaptionPresentation.visibleSequence(timeline.cues, 0, 12501).isEmpty())
    }

    @Test fun timelineIsBoundedAndReportsOverflow() {
        val cues = (0..2).map { CaptionCue("cue$it", 0, 0, 1000) }
        val first = DirectCueTimeline.append(emptyList(), cues, 1000)
        val second = DirectCueTimeline.append(first.cues, cues, 1000)
        val third = DirectCueTimeline.append(second.cues, cues, 1000)
        check(third.cues.size == 6)
        check(third.overflow == 3)
    }

    @Test fun timelineSurvivesProcessSerialization() {
        val cue = CaptionCue("tekst", 0, 0, 1000)
        val state = CaptionPipelineState(cue = cue, cueSequence = arrayListOf(cue))
        val bytes = ByteArrayOutputStream()
        ObjectOutputStream(bytes).use { it.writeObject(state) }
        val restored = ObjectInputStream(ByteArrayInputStream(bytes.toByteArray())).use {
            it.readObject() as CaptionPipelineState
        }
        check(restored.cueSequence == listOf(cue))
    }

    @Test fun schedulerReleasesSpeechBeforeTextAndKeepsOtherOutputs() = runBlocking {
        val channel = Channel<AudioWindow>(6)
        repeat(3) { channel.send(window(it * 2_000_000L)) }
        channel.close()
        val events = mutableListOf<String>()
        val states = mutableListOf<CaptionPipelineState>()
        var speechCount = 0
        var warm = false
        val voice = object : SpeechEngine {
            override suspend fun transcribe(samples: FloatArray, language: String): SpeechText {
                if (!warm) { warm = true; events.add("load") }
                return SpeechText("pl", "word${++speechCount}", 0, 2000)
            }
            override fun releaseWorkingMemory() { if (warm) { warm = false; events.add("release") } }
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val translator = object : CaptionTranslator {
            override suspend fun prepare(target: String, progress: (Int) -> Unit) = Unit
            override suspend fun translate(text: String): String = error("expected batch")
            override suspend fun translateBatch(texts: List<String>): List<String> {
                check(!warm)
                check(texts == listOf("word1", "word2", "word3"))
                events.add("batch")
                return listOf("أولاً", "", "ثالثاً")
            }
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val input = object : CaptionAudioInput {
            override val positionUs = 6_000_000L
            override fun open() = error("feed already open")
        }
        DirectSpeechScheduler { 1000L }.run(channel, input, voice, translator,
            CaptionDevice { true }, { true }, states::add)
        check(events == listOf("load", "release", "batch"))
        val published = states.first { it.cueSequence.isNotEmpty() }
        check(published.cueSequence.map { it.text } == listOf("أولاً", "ثالثاً"))
        check(published.cueSequence.map { it.startUs } == listOf(0L, 4_000_000L))
    }

    @Test fun schedulerUsesStreamingGroupAndReleasesBeforeTranslation() = runBlocking {
        val channel = Channel<AudioWindow>(3)
        repeat(3) { channel.send(window(it * 2_000_000L)) }
        channel.close()
        var held = false
        var groups = 0
        val states = mutableListOf<CaptionPipelineState>()
        val voice = object : SpeechEngine, GroupedSpeechEngine {
            override suspend fun transcribe(samples: FloatArray, language: String): SpeechText = error("not streaming")
            override suspend fun transcribeGroup(windows: List<AudioWindow>, beforeWindow: () -> Unit): List<TimedSpeech> {
                check(windows.size == 3)
                windows.forEach { beforeWindow() }
                groups++
                held = true
                return listOf(TimedSpeech("pierwsze", 0, 3_000_000), TimedSpeech("drugie", 3_000_000, 6_000_000))
            }
            override fun releaseWorkingMemory() { held = false }
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val text = object : CaptionTranslator {
            override suspend fun prepare(target: String, progress: (Int) -> Unit) = Unit
            override suspend fun translate(text: String): String = error("not batched")
            override suspend fun translateBatch(texts: List<String>): List<String> {
                check(!held && texts == listOf("pierwsze", "drugie"))
                return listOf("أولاً", "ثانياً")
            }
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val input = object : CaptionAudioInput {
            override val positionUs = 6_000_000L
            override fun open() = error("feed already open")
        }
        DirectSpeechScheduler { 1000L }.run(channel, input, voice, text, CaptionDevice { true }, { true }, states::add)
        check(groups == 1)
        check(states.first { it.cueSequence.isNotEmpty() }.cueSequence.map { it.endUs } == listOf(3_000_000L, 6_000_000L))
    }

    @Test fun memoryRejectionPreventsTextInference() = runBlocking {
        val channel = Channel<AudioWindow>(1)
        channel.send(window(0)); channel.close()
        var released = false
        val voice = object : SpeechEngine {
            override suspend fun transcribe(samples: FloatArray, language: String): SpeechText = error("memory guard bypassed")
            override fun releaseWorkingMemory() { released = true }
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val translator = object : CaptionTranslator {
            override suspend fun prepare(target: String, progress: (Int) -> Unit) = Unit
            override suspend fun translate(text: String): String = error("memory guard bypassed")
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val input = object : CaptionAudioInput {
            override val positionUs = 2_000_000L
            override fun open() = error("feed already open")
        }
        try {
            DirectSpeechScheduler { 1000L }.run(channel, input, voice, translator,
                CaptionDevice { false }, { true }, {})
            error("expected memory rejection")
        } catch (_: CaptionMemoryException) { check(released) }
    }

    @Test fun trialRefreshKeepsOrderAndAccountsOnlyUnfinishableWindows() = runBlocking {
        val channel = Channel<AudioWindow>(8)
        val values = (0..7).map { window(it * 2_000_000L) }
        values.forEach { channel.send(it) }
        channel.close()
        val queue = DirectSpeechWindows(channel)
        val group = checkNotNull(queue.next(4))
        val refreshed = queue.refresh(group) { it.first().startUs >= 4_000_000L }
        check(refreshed.replaced == values.take(2))
        check(refreshed.windows == values.subList(2, 6))
        check(queue.nextReady(4) == values.drop(6))
        check(queue.nextReady(4) == null)
    }

    @Test fun trialRefreshDoesNotDiscardFreshOrOutOfOrderAudio() = runBlocking {
        val channel = Channel<AudioWindow>(8)
        val values = listOf(window(0), window(2_000_000), window(4_000_000),
            window(6_000_000), window(1_000_000))
        values.forEach { channel.send(it) }; channel.close()
        val queue = DirectSpeechWindows(channel)
        val group = checkNotNull(queue.next(4))
        check(queue.refresh(group) { true }.replaced.isEmpty())
        val refreshed = queue.refresh(group) { false }
        check(refreshed.replaced.isEmpty() && refreshed.windows == group)
        check(queue.nextReady(4) == values.takeLast(1))
    }

    @Test fun warmSpeechOnlyGroupReusesModelButNeverOverlapsTextInference() = runBlocking {
        CaptionDiagnosticJournal.clear()
        val channel = Channel<AudioWindow>(6)
        repeat(6) { channel.send(window(it * 2_000_000L)) }; channel.close()
        var held = false
        var loads = 0
        var releases = 0
        var groups = 0
        var translations = 0
        val voice = object : SpeechEngine, GroupedSpeechEngine {
            override val lastGroupDecodeMillis: Long get() = 5000L
            override val lastGroupFixedMillis: Long get() = 4000L
            override suspend fun transcribe(samples: FloatArray, language: String): SpeechText = error("not grouped")
            override suspend fun transcribeGroup(windows: List<AudioWindow>, beforeWindow: () -> Unit): List<TimedSpeech> {
                beforeWindow()
                if (!held) { loads++; held = true }
                return if (++groups == 1) emptyList() else listOf(TimedSpeech("dzień dobry", 6_000_000, 12_000_000))
            }
            override fun releaseWorkingMemory() { if (held) { releases++; held = false } }
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val text = object : CaptionTranslator {
            override suspend fun prepare(target: String, progress: (Int) -> Unit) = Unit
            override suspend fun translate(text: String): String {
                check(!held); translations++; return "صباح الخير"
            }
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val input = object : CaptionAudioInput {
            override val positionUs = 12_000_000L
            override fun open() = error("feed already open")
        }
        DirectSpeechScheduler { 1000L }.run(channel, input, voice, text, CaptionDevice { true }, { true }, {})
        check(groups == 2 && loads == 1 && releases == 1 && translations == 1 && !held)
        check(CaptionDiagnosticJournal.summaries().any { it.endsWith("warm=1,speech_only=1") })
        check(CaptionDiagnosticJournal.summaries().any { it.endsWith("n=2,audio_ms=12000,decode_ms=10000,setup_ms=8000") })
        CaptionDiagnosticJournal.clear()
    }

    @Test fun speechOnlyModelReleasesWhenInputCloses() = runBlocking {
        val channel = Channel<AudioWindow>(1)
        channel.send(window(0)); channel.close()
        var held = false
        val voice = object : SpeechEngine, GroupedSpeechEngine {
            override suspend fun transcribe(samples: FloatArray, language: String): SpeechText = error("not grouped")
            override suspend fun transcribeGroup(windows: List<AudioWindow>, beforeWindow: () -> Unit): List<TimedSpeech> {
                beforeWindow(); held = true; return emptyList()
            }
            override fun releaseWorkingMemory() { held = false }
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val text = object : CaptionTranslator {
            override suspend fun prepare(target: String, progress: (Int) -> Unit) = Unit
            override suspend fun translate(text: String): String = error("no speech")
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val input = object : CaptionAudioInput {
            override val positionUs = 2_000_000L
            override fun open() = error("feed already open")
        }
        DirectSpeechScheduler { 1000L }.run(channel, input, voice, text, CaptionDevice { true }, { true }, {})
        check(!held)
    }

}