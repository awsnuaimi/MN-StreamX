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
        check(result.last().startUs == 6_000_000L && result.last().endUs == 8_000_000L)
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
}