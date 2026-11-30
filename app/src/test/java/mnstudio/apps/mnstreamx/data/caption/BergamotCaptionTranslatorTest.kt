package mnstudio.apps.mnstreamx.data.caption

import java.io.File
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.test.runTest
import mnstudio.apps.mnstreamx.domain.caption.CaptionDeadlineException
import mnstudio.apps.mnstreamx.domain.model.CaptionStage
import mnstudio.apps.mnstreamx.domain.repository.CaptionDevice
import org.junit.Assert.*
import org.junit.Test

class BergamotCaptionTranslatorTest {
    private class Runtime : BergamotRuntime {
        var time = 0L
        var created = 0
        var released = 0
        var timeout = false
        val budgets = mutableListOf<Int>()
        override fun create(model: String, vocabulary: String, shortlist: String): Long {
            time += 15000
            return (++created).toLong()
        }
        override fun translate(handle: Long, text: String, budgetMillis: Int): String {
            budgets += budgetMillis
            time += if (timeout) 8100 else 1000
            if (timeout) throw TimeoutException()
            return if (handle % 2L == 1L) "Good morning" else "صباح الخير"
        }
        override fun cancel(handle: Long) = Unit
        override fun release(handle: Long) { released++; time += 2000 }
    }

    private fun translator(runtime: Runtime) = BergamotCaptionTranslator(
        BergamotModelSource { pack, _ -> File(pack.id) }, CaptionDevice { true },
        keepWarm = { false }, nativeFactory = { runtime }, now = { runtime.time })

    @Test fun serialModelLoadingAndReleaseDoNotConsumeTheTwoHopComputeBudget() = runTest {
        val runtime = Runtime()
        val translator = translator(runtime)
        translator.prepareRoute("pl", "ar") {}
        repeat(2) {
            assertEquals("صباح الخير", translator.translate("dzień dobry"))
        }
        assertEquals(listOf(8000, 7000, 8000, 7000), runtime.budgets)
        assertEquals(4, runtime.created)
        assertEquals(4, runtime.released)
        translator.close()
    }

    @Test fun aNativeInferenceTimeoutRetainsItsStageAndComputeDuration() = runTest {
        val runtime = Runtime().apply { timeout = true }
        val translator = translator(runtime)
        translator.prepareRoute("pl", "ar") {}
        try {
            translator.translate("dzień dobry")
            fail("An actual inference timeout must be propagated")
        } catch (error: CaptionDeadlineException) {
            assertEquals(CaptionStage.TRANSLATION, error.stage)
            assertEquals(8100L, error.elapsedMillis)
            assertEquals(8000L, error.budgetMillis)
        } finally {
            translator.close()
        }
        assertEquals(1, runtime.released)
    }
}