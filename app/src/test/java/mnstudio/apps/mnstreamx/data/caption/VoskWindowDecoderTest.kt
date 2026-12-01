package mnstudio.apps.mnstreamx.data.caption

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class VoskWindowDecoderTest {
    @Test fun aSlowPolishDecodeConsumesEverySampleBeforeFinalizing() = runTest {
        var time = 0L
        var chunks = 0
        var finalized = false
        val result = VoskWindowDecoder { time }.decode(FloatArray(32000), "pl",
            object : VoskWindowRecognizer {
                override fun reset() = Unit
                override fun accept(samples: ShortArray): String? {
                    chunks++
                    time += 10440
                    return if (chunks == 1) "dzień" else null
                }
                override fun finish(): String { finalized = true; return "dobry" }
            })
        assertEquals(20, chunks)
        assertTrue(finalized)
        assertEquals("dzień dobry", result.text)
        assertEquals(2000L, result.endMillis)
        assertEquals("pl", result.language)
    }

    @Test fun otherVoskRoutesRetainTheExistingDecodeAllowance() = runTest {
        var time = 0L
        var accepted = 0
        val result = VoskWindowDecoder { time }.decode(FloatArray(32000), "hi",
            object : VoskWindowRecognizer {
                override fun reset() = Unit
                override fun accept(samples: ShortArray): String? {
                    accepted += samples.size
                    time += 9000
                    return null
                }
                override fun finish() = "text"
            })
        assertEquals(1600, accepted)
        assertEquals(100L, result.endMillis)
    }

    @Test fun fullWindowsRetainTheirCompleteAudioRange() = runTest {
        var time = 0L
        var accepted = 0
        val result = VoskWindowDecoder { time }.decode(FloatArray(32000), "pl",
            object : VoskWindowRecognizer {
                override fun reset() = Unit
                override fun accept(samples: ShortArray): String? {
                    accepted += samples.size
                    time += 20
                    return null
                }
                override fun finish() = "dzień dobry"
            })
        assertEquals(32000, accepted)
        assertEquals(2000L, result.endMillis)
        assertEquals("dzień dobry", result.text)
    }

    @Test fun cancellationNeverFinalizesOrPublishesAnAbortedWindow() = runTest {
        var finalized = false
        val job = kotlinx.coroutines.Job()
        try {
            kotlinx.coroutines.withContext(job) {
                VoskWindowDecoder().decode(FloatArray(32000), "pl", object : VoskWindowRecognizer {
                    override fun reset() = Unit
                    override fun accept(samples: ShortArray): String? {
                        job.cancel()
                        return "partial"
                    }
                    override fun finish(): String { finalized = true; return "discard" }
                })
            }
            fail("Cancellation must escape the decoder")
        } catch (_: CancellationException) {
            assertFalse(finalized)
        }
    }
}