package mnstudio.apps.mnstreamx.domain.caption

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import mnstudio.apps.mnstreamx.domain.model.*
import mnstudio.apps.mnstreamx.domain.repository.*
import org.junit.Test

class DirectProgressiveSchedulerTest {
    private class Fixture(count: Int = 3) {
        val channel = Channel<AudioWindow>(count)
        val states = mutableListOf<CaptionPipelineState>()
        var running = true
        var position = count * 2_000_000L
        var clock = 1000L
        var held = false
        var textCalls = 0
        var textReleases = 0
        var groups = 0
        var repeatInputs = false
        var stopAtTiming = false
        init {
            repeat(count) { check(channel.trySend(AudioWindow(FloatArray(32_000), it * 2_000_000L)).isSuccess) }
            channel.close()
        }
        val input = object : CaptionAudioInput {
            override val positionUs get() = position
            override fun open() = error("already open")
        }
        val voice: SpeechEngine = object : SpeechEngine, GroupedSpeechEngine {
            override suspend fun transcribe(samples: FloatArray, language: String): SpeechText = error("grouped only")
            override suspend fun transcribeGroup(windows: List<AudioWindow>, beforeWindow: () -> Unit): List<TimedSpeech> {
                beforeWindow(); held = true; groups++
                return windows.mapIndexed { i, item -> TimedSpeech(
                    if (repeatInputs) "tekst$i" else "tekst${item.startUs}", item.startUs, item.startUs + 2_000_000) }
            }
            override fun releaseWorkingMemory() { held = false }
            override fun cancel() = Unit
            override fun close() = Unit
        }
        suspend fun run(block: suspend (List<String>, (Int, String) -> Unit) -> Unit) {
            val text = object : CaptionTranslator, ProgressiveCaptionTranslator {
                override suspend fun prepare(target: String, progress: (Int) -> Unit) = Unit
                override suspend fun translate(text: String): String = error("progressive only")
                override suspend fun translateProgressively(texts: List<String>, delivered: (Int, String) -> Unit) {
                    check(!held); textCalls++; block(texts, delivered)
                }
                override fun releaseWorkingMemory() { textReleases++ }
                override fun cancel() = Unit
                override fun close() = Unit
            }
            DirectSpeechScheduler { clock }.run(channel, input, voice, text, CaptionDevice { true }, { running }) {
                states.add(it)
                if (stopAtTiming && it.timing != null) running = false
            }
        }
        fun latest() = states.last().cueSequence
        fun timed() = states.filter { it.timing != null }
    }
    @Test fun completedCueSurvivesDeadlineWithoutDuplicate() = runBlocking {
        val f = Fixture().apply { stopAtTiming = true }
        CaptionDiagnosticJournal.clear()
        try {
            f.run { inputs, deliver ->
                check(inputs.size == 3)
                deliver(0, "أولاً")
                check(f.latest().map { it.text } == listOf("أولاً"))
                check(f.states.last().timing == null)
                f.clock += 1000
                deliver(2, "ثالثاً")
                check(f.latest().map { it.text } == listOf("أولاً"))
                throw CaptionDeadlineException(CaptionStage.TRANSLATION, 12_000, 12_000)
            }
            val result = f.timed().single().cueSequence
            check(result.map { it.text } == listOf("أولاً", "ثالثاً"))
            check(result.map { it.startUs } == listOf(0L, 4_000_000L))
            check(CaptionDiagnosticJournal.summaries().any { it.endsWith("ready=2,stale=0") })
            check(!f.held && f.textReleases == 2)
        } finally { CaptionDiagnosticJournal.clear() }
    }
    @Test fun outOfOrderCompletionAndRejectedSlotPreserveCueOrder() = runBlocking {
        val f = Fixture().apply { stopAtTiming = true }
        f.run { _, deliver ->
            deliver(2, "ثالثاً"); check(f.latest().isEmpty())
            deliver(0, "أولاً"); check(f.latest().map { it.text } == listOf("أولاً"))
            deliver(1, ""); check(f.latest().map { it.text } == listOf("أولاً", "ثالثاً"))
        }
        check(f.timed().single().cueSequence.map { it.text } == listOf("أولاً", "ثالثاً"))
    }
    @Test fun staleResultCannotBePublishedAfterMediaClockAdvances() = runBlocking {
        val f = Fixture().apply { stopAtTiming = true }
        f.run { _, deliver ->
            deliver(0, "أولاً"); f.position = 45_000_000L
            deliver(1, "قديمة"); deliver(2, "قديمة جداً")
        }
        check(f.timed().single().cueSequence.map { it.text } == listOf("أولاً"))
    }
    @Test fun cancelledSessionCannotPublishLaterCallbacksAndReleasesMemory() = runBlocking {
        val f = Fixture()
        val failure = runCatching {
            f.run { _, deliver ->
                deliver(0, "أولاً"); f.running = false; deliver(1, "لن تظهر")
            }
        }.exceptionOrNull()
        check(failure is CancellationException)
        check(f.states.flatMap { it.cueSequence }.map { it.text } == listOf("أولاً"))
        check(!f.held && f.textReleases == 2)
    }
    @Test fun exactCacheSurvivesAcrossGroupsWithoutNativeOverlap() = runBlocking {
        val f = Fixture(6).apply { repeatInputs = true }
        f.run { _, deliver ->
            deliver(0, "أولاً"); deliver(1, "ثانياً"); deliver(2, "ثالثاً")
        }
        check(f.groups == 2 && f.textCalls == 1 && !f.held)
        check(f.timed().size == 2)
        check(f.timed().last().cueSequence.map { it.startUs } == (0..5).map { it * 2_000_000L })
    }
}
