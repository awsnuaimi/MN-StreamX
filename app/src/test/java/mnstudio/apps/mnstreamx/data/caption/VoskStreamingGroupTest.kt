package mnstudio.apps.mnstreamx.data.caption

import kotlinx.coroutines.runBlocking
import mnstudio.apps.mnstreamx.domain.caption.AudioWindow
import org.junit.Test

class VoskStreamingGroupTest {
    private fun window(start: Long) = AudioWindow(FloatArray(32000), start)
    private class Fake : VoskWindowRecognizer {
        var resets = 0
        var finishes = 0
        var samples = 0
        override fun reset() { resets++ }
        override fun accept(samples: ShortArray): String? {
            this.samples += samples.size
            return if (this.samples == 48_000) "pierwsze zdanie" else null
        }
        override fun finish(): String { finishes++; return "ostatnie zdanie" }
    }
    @Test fun contiguousWindowsShareOneResetAndFinalization() = runBlocking {
        val fake = Fake()
        val result = VoskWindowDecoder().decodeGroup(listOf(window(0), window(2_000_000), window(4_000_000)), fake) {}
        check(fake.resets == 1 && fake.finishes == 1 && fake.samples == 96000)
        check(result.map { it.text } == listOf("pierwsze zdanie", "ostatnie zdanie"))
        check(result.first().startUs == 0L && result.first().endUs == 3_000_000L)
        check(result.last().endUs == 6_000_000L)
    }
    @Test fun discontinuityFlushesAndDoesNotJoinSpeechAcrossLostAudio() = runBlocking {
        val fake = Fake()
        val result = VoskWindowDecoder().decodeGroup(listOf(window(0), window(6_000_000)), fake) {}
        check(fake.resets == 2 && fake.finishes == 2)
        check(result.first().endUs == 2_000_000L)
        check(result.map { it.startUs } == listOf(0L, 6_000_000L, 7_000_000L))
        check(result.map { it.endUs } == listOf(2_000_000L, 7_000_000L, 8_000_000L))
    }
    @Test fun admissionRunsBeforeEachWindow() = runBlocking {
        var admissions = 0
        val fake = Fake()
        VoskWindowDecoder().decodeGroup(listOf(window(0), window(2_000_000)), fake) { admissions++ }
        check(admissions == 2)
    }
    @Test fun twelveSecondsKeepOneRecognizerContext() = runBlocking {
        val fake = Fake()
        val result = VoskWindowDecoder().decodeGroup((0..5).map { window(it * 2_000_000L) }, fake) {}
        check(fake.samples == 192000 && fake.resets == 1 && fake.finishes == 1)
        check(result.last().endUs == 12_000_000L)
    }
    @Test fun reusablePcmBufferDoesNotChangeSamplesOrDropTail() = runBlocking {
        val input = FloatArray(32013) { index -> ((index % 65536) - 32768) / 32768f }
        input[12] = Float.NaN
        val received = ArrayList<Short>()
        val fullChunks = ArrayList<ShortArray>()
        val voice = object : VoskWindowRecognizer {
            override fun reset() = Unit
            override fun accept(samples: ShortArray): String? {
                if (samples.size == 1600) fullChunks.add(samples)
                received.addAll(samples.toList())
                return null
            }
            override fun finish() = "test"
        }
        VoskWindowDecoder().decodeGroup(listOf(AudioWindow(input, 0)), voice) {}
        check(received.toShortArray().contentEquals(
            mnstudio.apps.mnstreamx.domain.caption.CaptionPcm16.shorts(input, 0, input.size)))
        check(fullChunks.size == 20 && fullChunks.all { it === fullChunks.first() })
    }

    @Test fun nativeEndpointsInOneWindowKeepIndependentTextAndTimes() = runBlocking {
        var accepted = 0
        val voice = object : VoskWindowRecognizer {
            override fun reset() = Unit
            override fun accept(samples: ShortArray): String? {
                accepted += samples.size
                return when (accepted) { 8000 -> "nie wiem"; 24000 -> "jutro wrócę"; else -> null }
            }
            override fun finish() = "dobranoc"
        }
        val result = VoskWindowDecoder().decodeGroup(listOf(window(0)), voice) {}
        check(result.map { it.text } == listOf("nie wiem", "jutro wrócę", "dobranoc"))
        check(result.map { it.startUs } == listOf(0L, 500000L, 1500000L))
        check(result.map { it.endUs } == listOf(500000L, 1500000L, 2000000L))
        check(accepted == 32000)
    }

    @Test fun excessEndpointsAreCountedWithoutMergingOrDroppingPcm() = runBlocking {
        mnstudio.apps.mnstreamx.domain.caption.CaptionDiagnosticJournal.clear()
        var count = 0
        var accepted = 0
        val voice = object : VoskWindowRecognizer {
            override fun reset() = Unit
            override fun accept(samples: ShortArray): String {
                accepted += samples.size
                return "tekst${++count}"
            }
            override fun finish() = "ostatni"
        }
        try {
            val result = VoskWindowDecoder().decodeGroup(listOf(window(0)), voice) {}
            check(accepted == 32000 && count == 20)
            check(result.map { it.text } == (1..6).map { "tekst$it" })
            check(result.zipWithNext().all { (a, b) -> a.endUs == b.startUs })
            check(mnstudio.apps.mnstreamx.domain.caption.CaptionDiagnosticJournal.snapshot().contains(
                "DIRECT_ENDPOINTS | 0 ms | ready=6,overflow=15"))
        } finally { mnstudio.apps.mnstreamx.domain.caption.CaptionDiagnosticJournal.clear() }
    }

    @Test fun singleDecodeReusesFullChunksWithoutChangingPcmOrTail() = runBlocking {
        val input = FloatArray(32013) { index -> ((index % 65536) - 32768) / 32768f }
        val received = ArrayList<Short>()
        val fullChunks = ArrayList<ShortArray>()
        val voice = object : VoskWindowRecognizer {
            override fun reset() = Unit
            override fun accept(samples: ShortArray): String? {
                if (samples.size == 1600) fullChunks.add(samples)
                received.addAll(samples.toList())
                return null
            }
            override fun finish() = "test"
        }
        VoskWindowDecoder().decode(input, "pl", voice)
        check(received.toShortArray().contentEquals(
            mnstudio.apps.mnstreamx.domain.caption.CaptionPcm16.shorts(input, 0, input.size)))
        check(fullChunks.size == 20 && fullChunks.all { it === fullChunks.first() })
    }
}
