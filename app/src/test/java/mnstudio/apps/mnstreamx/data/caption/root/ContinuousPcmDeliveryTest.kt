package mnstudio.apps.mnstreamx.data.caption.root

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import mnstudio.apps.mnstreamx.domain.caption.*
import mnstudio.apps.mnstreamx.player.caption.CaptionAudioTap
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ContinuousPcmDeliveryTest {
    private data class Result(val firstCueMs: Long, val phrases: List<String>, val nativeCalls: Int)

    @Test fun theSameRecognizerAndPcmPublishTheFirstCueBeforeTheOldTwoSecondPacketWasAvailable() = runTest {
        suspend fun run(continuous: Boolean): Result {
            val began = testScheduler.currentTime
            val tap = CaptionAudioTap().apply { limitWindow(2000) }
            val input = object : CaptionAudioInput {
                override val positionUs get() = tap.positionUs
                override fun open() = error("explicit continuous feed required")
                override fun openContinuous() = if (continuous) tap.openContinuous() else tap.openBuffered()
            }
            var calls = 0
            val recognizer = object : RootSpeechRecognizer {
                override fun accept(pcm: ShortArray): RootSpeechRecognizer.Endpoint? {
                    calls++
                    return when (calls) {
                        5 -> RootSpeechRecognizer.Endpoint("phrase one", 0.0, 0.5)
                        15 -> RootSpeechRecognizer.Endpoint("phrase two", 0.5, 1.5)
                        else -> null
                    }
                }
                override fun finish() = RootSpeechRecognizer.Endpoint("")
                override fun reset() = error("continuous timestamps must not reset recognition")
            }
            var first: Long? = null; val phrases = mutableListOf<String>()
            val task = launch {
                ContinuousCaptionScheduler(StandardTestDispatcher(testScheduler), { testScheduler.currentTime })
                    .run(input, ResidentSpeechVoice(recognizer) {}, ContinuousCaptionScheduler.Text { text, _ ->
                        phrases += text; delay(100); ContinuousCaptionScheduler.Translation.Accepted("مرحبا")
                    }) { state ->
                        val cue = state.cue
                        if (cue != null && first == null) first = cue.producedAtMillis - began
                    }
            }
            runCurrent()
            repeat(4) { index ->
                advanceTimeBy(500)
                val pcm = ByteBuffer.allocate(16000).order(ByteOrder.LITTLE_ENDIAN).apply {
                    repeat(8000) { putShort(16000) }; flip()
                }
                tap.position((index + 1) * 500_000L)
                tap.accept(pcm, index * 500_000L, PcmFormat(16000, 1, 2)); runCurrent()
                assertEquals(0, pcm.position())
            }
            advanceTimeBy(300); runCurrent(); task.cancelAndJoin()
            return Result(checkNotNull(first), phrases, calls)
        }
        val old = run(false); val current = run(true)
        assertEquals(2100L, old.firstCueMs); assertEquals(600L, current.firstCueMs)
        assertEquals(listOf("phrase one", "phrase two"), current.phrases)
        assertEquals(old.phrases, current.phrases)
        assertEquals(20, old.nativeCalls); assertEquals(old.nativeCalls, current.nativeCalls)
    }
}