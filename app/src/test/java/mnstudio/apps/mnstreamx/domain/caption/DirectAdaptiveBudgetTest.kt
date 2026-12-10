package mnstudio.apps.mnstreamx.domain.caption

import org.junit.Test
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import mnstudio.apps.mnstreamx.domain.model.*
import mnstudio.apps.mnstreamx.domain.repository.*

class DirectAdaptiveBudgetTest {
    @Test fun noMeasurementsPreserveBaseline() {
        val policy = DirectAdaptiveBudget()
        check(policy.textLimit == 3 && policy.textReserveMillis == 0L)
        check(policy.forecast(6000, 16000) == 16000L)
        check(policy.fitSpeech(listOf(1, 2, 3), { 2000L }, { _, _ -> false }) == listOf(1, 2, 3))
    }
    @Test fun reportedSingleCyclePredictsMoreThanTwentyEightSecondsForSixSecondsOfAudio() {
        val policy = DirectAdaptiveBudget()
        policy.observe(2000, 3645, 12042, 9524, 1, true)
        check(policy.textLimit == 1 && policy.textReserveMillis == 9524L)
        check(policy.forecast(6000, 17391) in 28_000L..30_000L)
        val selected = policy.fitSpeech(listOf(6L, 4L, 2L), { 2000L }) { age, cost ->
            age * 1000 + cost <= 33391L
        }
        check(selected == listOf(4L, 2L))
    }
    @Test fun recentUncachedTextAndAllCachedTextRemainInOrder() {
        val policy = DirectAdaptiveBudget()
        policy.observe(2000, 3645, 12042, 9524, 1, true)
        check(policy.fitText(listOf("a", "cached", "b", "c", "cached2")) { it.startsWith("cached") } ==
            listOf("cached", "c", "cached2"))
    }
    @Test fun deadlineIsNotDividedIntoFalselyFastInputs() {
        val policy = DirectAdaptiveBudget()
        policy.observe(6000, 10000, 18819, 12968, 3, false)
        check(policy.textLimit == 1)
        check(policy.textReserveMillis > 6000)
    }
    @Test fun repeatedFastSingleMeasurementsRestoreNormalBatching() {
        val policy = DirectAdaptiveBudget()
        policy.observe(2000, 3645, 12042, 9524, 1, true)
        repeat(12) { policy.observe(2000, 1000, 2000, 2000, 1, true) }
        check(policy.textLimit == 3)
        check(policy.forecast(6000, 16000) == 16000L)
    }
    @Test fun impossibleForecastKeepsAtMostOneProbe() {
        val policy = DirectAdaptiveBudget()
        policy.observe(2000, 20000, 30000, 11000, 1, true)
        check(policy.fitSpeech(listOf(1, 2, 3), { 2000L }, { _, _ -> false }) == listOf(3))
        check(policy.fitSpeech(emptyList<Int>(), { 2000L }, { _, _ -> false }).isEmpty())
    }
    @Test fun invalidMeasurementCannotChangePolicy() {
        val policy = DirectAdaptiveBudget()
        policy.observe(0, 5000, 5000, 10000, 1, true)
        policy.observe(2000, 5000, 4000, 10000, 1, true)
        check(policy.textLimit == 3)
    }
    @Test fun measuredSlowNativeCycleLimitsNextTextBatchWithoutOverlappingModels() = runBlocking {
        CaptionDiagnosticJournal.clear()
        val channel = Channel<AudioWindow>(8)
        channel.send(AudioWindow(FloatArray(32000), 0))
        var clock = 0L
        var position = 2_000_000L
        var held = false
        var groups = 0
        var running = true
        val sizes = mutableListOf<Int>()
        val voice = object : SpeechEngine, GroupedSpeechEngine {
            override val lastGroupDecodeMillis get() = 3645L
            override suspend fun transcribe(samples: FloatArray, language: String): SpeechText = error("grouped only")
            override suspend fun transcribeGroup(windows: List<AudioWindow>, beforeWindow: () -> Unit): List<TimedSpeech> {
                beforeWindow()
                check(!held); held = true
                groups++
                clock += 12042
                return windows.map { TimedSpeech("tekst${it.startUs}", it.startUs, it.startUs + 2_000_000L) }
            }
            override fun releaseWorkingMemory() { held = false }
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val text = object : CaptionTranslator, ProgressiveCaptionTranslator {
            override suspend fun prepare(target: String, progress: (Int) -> Unit) = Unit
            override suspend fun translate(text: String): String = error("progressive only")
            override suspend fun translateProgressively(texts: List<String>, delivered: (Int, String) -> Unit) {
                check(!held)
                sizes.add(texts.size)
                clock += 9524
                texts.indices.forEach { delivered(it, "ترجمة ${texts[it]}") }
                if (sizes.size == 1) {
                    repeat(3) { channel.send(AudioWindow(FloatArray(32000), 2_000_000L + it * 2_000_000L)) }
                    position = 8_000_000L
                    channel.close()
                }
            }
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val input = object : CaptionAudioInput {
            override val positionUs get() = position
            override fun open() = error("already open")
        }
        try {
            DirectSpeechScheduler { clock }.run(channel, input, voice, text, CaptionDevice { true }, { running }) {
                if (it.timing != null && sizes.size == 2) running = false
            }
            check(groups == 2 && sizes == listOf(1, 1) && !held)
            check(CaptionDiagnosticJournal.summaries().any { it == "DIRECT_BUDGET_TOTAL | 0 ms | speech_drop=0,text_drop=2" })
        } finally { channel.cancel(); CaptionDiagnosticJournal.clear() }
    }
}
