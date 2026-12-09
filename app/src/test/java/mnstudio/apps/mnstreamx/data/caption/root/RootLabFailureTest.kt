package mnstudio.apps.mnstreamx.data.caption.root

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import mnstudio.apps.mnstreamx.data.caption.direct.DirectRejectionReason
import mnstudio.apps.mnstreamx.data.caption.direct.DirectTranslationRejected
import mnstudio.apps.mnstreamx.data.caption.direct.DirectEngineFailure
import mnstudio.apps.mnstreamx.data.caption.direct.DirectEngineFault

class RootLabFailureTest {
    @Test fun decoderWiringFaultsKeepTheirFixedFatalCodes() {
        for (fault in DirectEngineFault.entries)
            assertEquals(fault.code, RootLabFailure.reason(ExecutionException(DirectEngineFailure(fault))))
    }
    @Test fun strictDecoderRejectionsSurviveAsyncWrappersWithFixedCodes() {
        for ((reason, code) in listOf(DirectRejectionReason.REPETITION to "translation-repetition",
            DirectRejectionReason.NO_EOS to "translation-no-eos", DirectRejectionReason.NO_ARABIC to "translation-no-arabic"))
            assertEquals(code, RootLabFailure.reason(ExecutionException(DirectTranslationRejected(reason))))
    }
    @Test fun wrappedProportionalMemoryLimitsRemainContentFree() {
        assertEquals("projected-pss", RootLabFailure.reason(ExecutionException(IllegalStateException("projected-pss"))))
        assertEquals("pss-limit", RootLabFailure.reason(ExecutionException(IllegalStateException("pss-limit"))))
    }
    @Test fun directAdmissionReasonIsPreserved() {
        assertEquals("projected-rss", RootLabFailure.reason(IllegalStateException("projected-rss")))
    }
    @Test fun futureWrapperDoesNotHideMemoryRefusal() {
        val worker = Executors.newSingleThreadExecutor()
        try {
            val future = worker.submit<Unit> { error("projected-rss") }
            val failure = assertThrows(ExecutionException::class.java) { future.get(2, TimeUnit.SECONDS) }
            assertEquals("projected-rss", RootLabFailure.reason(failure))
        } finally { worker.shutdownNow() }
    }
    @Test fun nestedAsyncWrappersPreserveSystemPressure() {
        val error = CompletionException(ExecutionException(IllegalStateException("system-memory")))
        assertEquals("system-memory", RootLabFailure.reason(error))
    }
    @Test fun deepestAllowlistedReasonWinsOverGenericWorkerFailure() {
        val error = IllegalStateException("translation-worker-stopped", IllegalStateException("rss-limit"))
        assertEquals("rss-limit", RootLabFailure.reason(error))
    }
    @Test fun privateMessagesAreReplacedWithTheCauseType() {
        val error = ExecutionException(IllegalArgumentException("https://private.invalid/?key=secret"))
        assertEquals("IllegalArgumentException", RootLabFailure.reason(error))
    }
    @Test fun replayAuditFailuresExposeFixedCodesWithoutSourceText() {
        for (code in listOf("fixture-replay-empty", "fixture-replay-input-limit", "fixture-replay-invalid",
            "fixture-replay-ambiguous", "fixture-replay-incomplete"))
            assertEquals(code, RootLabFailure.reason(ExecutionException(IllegalStateException(code))))
        assertEquals("IllegalStateException", RootLabFailure.reason(IllegalStateException("dzień dobry private source")))
    }
    @Test fun cyclicCausesTerminateWithoutLosingAnAllowedReason() {
        val first = IllegalStateException("projected-rss")
        val second = IllegalArgumentException("private")
        first.initCause(second); second.initCause(first)
        assertEquals("projected-rss", RootLabFailure.reason(first))
    }
    @Test fun excessivelyDeepChainsRemainBounded() {
        var error: Throwable = IllegalStateException("private")
        repeat(50) { error = ExecutionException(error) }
        assertEquals("ExecutionException", RootLabFailure.reason(error))
    }
    @Test fun anonymousCauseHasANonemptySafeFallback() {
        val error = object : RuntimeException("private") {}
        assertEquals("Throwable", RootLabFailure.reason(error))
    }
}
