package mnstudio.apps.mnstreamx.data.caption.direct

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException

class DirectSerialMemoryGateTest {
    private val mib = DirectLabPolicy.MIB
    private fun sample(free: Long = 277, rss: Long = 180 * 1024L,
        threshold: Long = 64, low: Boolean = false) =
        DirectSerialMemoryGate.Sample(rss, free * mib, threshold * mib, low)

    @Test fun reportedDecoderRefusalCanRecoverOnlyAfterFreshMeasurementsPass() {
        val events = mutableListOf<String>()
        val values = ArrayDeque(listOf(sample(), sample(free = 320, rss = 140 * 1024L)))
        val gate = DirectSerialMemoryGate({ events += "read"; values.removeFirst() },
            { events += "trim"; true }, {})
        val result = gate.check("load:decoder_model.onnx", 192)
        assertEquals(listOf("read", "trim", "read"), events)
        assertTrue(result.trimAttempted); assertTrue(result.trimCompleted); assertNull(result.reason)
        assertEquals(288 * mib, result.requiredBytes)
        assertEquals(277 * mib, result.before.availableBytes); assertEquals(320 * mib, result.after.availableBytes)
    }

    @Test fun repeatedLowMemoryDoesNotLoopOrLowerTheRequiredBudget() {
        for (free in listOf(272L, 277L, 288L)) {
            var reads = 0; var trims = 0
            val gate = DirectSerialMemoryGate({ reads++; sample(free) }, { trims++; true }, {})
            val result = gate.check("load:decoder_with_past_model.onnx", 192)
            assertEquals(2, reads); assertEquals(1, trims)
            assertEquals(DirectSerialMemoryGate.Reason.FREE, result.reason)
            assertEquals(288 * mib, result.requiredBytes)
        }
    }

    @Test fun healthyBoundariesDoNotPurgeAndRetainOriginalAdmissionBudgets() {
        for ((stage, extra) in listOf("admission" to 256L, "tokenizer" to 64L,
            "load:encoder_model.onnx" to 144L, "load:decoder_model.onnx" to 192L,
            "load:decoder_with_past_model.onnx" to 192L)) {
            var reads = 0
            val gate = DirectSerialMemoryGate({ reads++; sample(free = 600) }, { error("unnecessary purge") }, {})
            val result = gate.check(stage, extra)
            assertEquals(1, reads); assertFalse(result.trimAttempted); assertNull(result.reason)
            assertEquals((96 + extra) * mib, result.requiredBytes)
        }
    }

    @Test fun inferenceTokenCallbacksAndUnknownStageNamesCannotTriggerPurges() {
        for (stage in listOf("encode", "first-token", "cached-token", "tokenize", "group-released",
            "load:unknown.onnx", "https://private.invalid")) {
            val result = DirectSerialMemoryGate({ sample(free = 10) }, { error("unsafe boundary") }, {})
                .check(stage, 24)
            assertEquals(DirectSerialMemoryGate.Stage.OTHER, result.stage)
            assertFalse(result.trimAttempted); assertEquals(DirectSerialMemoryGate.Reason.FREE, result.reason)
        }
    }

    @Test fun noZeroReserveCheckpointCanRetryUnderPressure() {
        val result = DirectSerialMemoryGate({ sample(free = 10) }, { error("no reserve") }, {})
            .check("admission", 0)
        assertFalse(result.trimAttempted); assertEquals(96 * mib, result.requiredBytes)
        assertEquals(DirectSerialMemoryGate.Reason.FREE, result.reason)
    }

    @Test fun androidLowMemoryVetoRemainsIndependentOfAvailableRam() {
        val result = DirectSerialMemoryGate({ sample(free = 600, low = true) }, { error("system veto") }, {})
            .check("load:decoder_model.onnx", 192)
        assertEquals(DirectSerialMemoryGate.Reason.SYSTEM, result.reason)
        assertFalse(result.trimAttempted)
    }

    @Test fun systemThresholdCanRequireMoreThanThePlaybackReserve() {
        val result = DirectSerialMemoryGate({ sample(free = 380, threshold = 200) }, { true }, {})
            .check("load:decoder_model.onnx", 192)
        assertEquals(392 * mib, result.requiredBytes)
        assertEquals(DirectSerialMemoryGate.Reason.FREE, result.reason)
    }

    @Test fun rssRefusalsCannotAdvertiseAFreeRamOnlyRecoveryBudget() {
        val result = DirectSerialMemoryGate({ sample(free = 600, rss = DirectLivePolicy.RSS_LIMIT_KIB + 1) },
            { true }, {}).check("load:decoder_model.onnx", 192)
        assertEquals(DirectSerialMemoryGate.Reason.RSS, result.reason)
        assertFalse(result.hasFreeRamBudget)
    }

    @Test fun anRssRecoveryRequiresTheRemeasuredCurrentRssToPass() {
        val values = ArrayDeque(listOf(sample(free = 600, rss = DirectLivePolicy.RSS_LIMIT_KIB + 1), sample(free = 600)))
        val result = DirectSerialMemoryGate({ values.removeFirst() }, { true }, {})
            .check("load:decoder_model.onnx", 192)
        assertTrue(result.trimAttempted); assertNull(result.reason); assertTrue(values.isEmpty())
    }

    @Test fun missingRssNeverTriggersReclamationOrAFreeRamOnlyRestart() {
        val result = DirectSerialMemoryGate({ sample(rss = 0) }, { error("invalid sample") }, {})
            .check("load:decoder_model.onnx", 192)
        assertEquals(DirectSerialMemoryGate.Reason.INVALID, result.reason)
        assertFalse(result.trimAttempted); assertFalse(result.hasFreeRamBudget)
    }

    @Test fun aSuccessfulTrimCannotOverrideWorsePostTrimMeasurements() {
        val values = ArrayDeque(listOf(sample(), sample(free = 600, rss = DirectLivePolicy.RSS_LIMIT_KIB + 1)))
        val result = DirectSerialMemoryGate({ values.removeFirst() }, { true }, {})
            .check("load:decoder_model.onnx", 192)
        assertTrue(result.trimCompleted); assertEquals(DirectSerialMemoryGate.Reason.RSS, result.reason)
    }

    @Test fun anUnavailableTrimStillRequiresASecondRealMemoryCheck() {
        var reads = 0
        val result = DirectSerialMemoryGate({ reads++; sample() }, { false }, {})
            .check("load:decoder_model.onnx", 192)
        assertEquals(2, reads); assertTrue(result.trimAttempted); assertFalse(result.trimCompleted)
        assertEquals(DirectSerialMemoryGate.Reason.FREE, result.reason)
    }

    @Test fun cancellationBeforeWorkAndAfterTrimPreventsFurtherReads() {
        val stop = CancellationException("stop")
        val first = DirectSerialMemoryGate({ error("read after stop") }, { error("trim after stop") }, { throw stop })
        assertSame(stop, assertThrows(CancellationException::class.java) { first.check("admission", 256) })
        var reads = 0; var trimmed = false
        val second = DirectSerialMemoryGate({ reads++; sample() }, { trimmed = true; true }, { if (trimmed) throw stop })
        assertSame(stop, assertThrows(CancellationException::class.java) { second.check("load:decoder_model.onnx", 192) })
        assertEquals(1, reads)
    }

    @Test fun reclaimFailuresPropagateWithoutInventingAHealthyMemorySample() {
        val failure = IllegalStateException("native failure")
        var reads = 0
        val gate = DirectSerialMemoryGate({ reads++; sample() }, { throw failure }, {})
        assertSame(failure, assertThrows(IllegalStateException::class.java) { gate.check("load:decoder_model.onnx", 192) })
        assertEquals(1, reads)
    }

    @Test fun largeOrNegativeValuesCannotWrapAdmissionIntoSuccess() {
        val huge = DirectSerialMemoryGate({ sample().copy(availableBytes = Long.MAX_VALUE, thresholdBytes = Long.MAX_VALUE) },
            { true }, {}).check("admission", 256)
        assertEquals(Long.MAX_VALUE, huge.requiredBytes); assertEquals(DirectSerialMemoryGate.Reason.FREE, huge.reason)
        assertThrows(IllegalArgumentException::class.java) {
            DirectSerialMemoryGate({ error("read") }, { true }, {}).check("admission", -1)
        }
    }
    @Test fun reported329MiBUsesSingleModeWithoutWaitingOrLoweringGraphGuards() = runBlocking {
        var trims = 0
        val gate = DirectSerialMemoryGate({ sample(free = 329, rss = 60 * 1024L) }, { trims++; true }, {})
        val result = gate.admit(pause = { error("unnecessary wait") })
        assertEquals(DirectSerialMemoryGate.AdmissionMode.SINGLE, result.mode)
        assertEquals(352 * mib, result.initial.requiredBytes)
        assertEquals(288 * mib, result.final.requiredBytes)
        assertEquals(1, trims)
        assertEquals(0, result.polls)
        assertNull(gate.check("load:decoder_model.onnx", 192).reason)
    }

    @Test fun fullAdmissionDoesNotWaitOrTrim() = runBlocking {
        val gate = DirectSerialMemoryGate({ sample(free = 400) }, { error("trim") }, {})
        val result = gate.admit(pause = { error("wait") })
        assertEquals(DirectSerialMemoryGate.AdmissionMode.FULL, result.mode)
        assertEquals(352 * mib, result.final.requiredBytes)
    }

    @Test fun lowFreeRamCanRecoverAfterOnePollButCannotSkipTheReserve() = runBlocking {
        val values = ArrayDeque(listOf(sample(free = 270), sample(free = 280), sample(free = 329)))
        var waits = 0
        val result = DirectSerialMemoryGate({ values.removeFirst() }, { true }, {})
            .admit(pause = { waits++ })
        assertEquals(DirectSerialMemoryGate.AdmissionMode.SINGLE, result.mode)
        assertEquals(1, waits)
        assertEquals(1, result.polls)
    }

    @Test fun persistentDeficitRemainsRefusedAfterFourPolls() = runBlocking {
        var reads = 0; var trims = 0
        val result = DirectSerialMemoryGate({ reads++; sample(free = 288) }, { trims++; true }, {})
            .admit(pause = {})
        assertEquals(DirectSerialMemoryGate.AdmissionMode.REFUSED, result.mode)
        assertEquals(6, reads)
        assertEquals(1, trims)
        assertEquals(4, result.polls)
    }

    @Test fun androidLowMemoryAndRssVetoesCannotUseSingleMode() = runBlocking {
        for (blocked in listOf(sample(free = 329, low = true),
            sample(free = 329, rss = DirectLivePolicy.RSS_LIMIT_KIB + 1), sample(free = 329, rss = 0))) {
            val result = DirectSerialMemoryGate({ blocked }, { true }, {}).admit(pause = { error("wait") })
            assertEquals(DirectSerialMemoryGate.AdmissionMode.REFUSED, result.mode)
        }
    }

    @Test fun aNewSystemVetoEndsPollingImmediately() = runBlocking {
        val values = ArrayDeque(listOf(sample(free = 270), sample(free = 280), sample(free = 400, low = true)))
        val result = DirectSerialMemoryGate({ values.removeFirst() }, { true }, {}).admit(pause = {})
        assertEquals(DirectSerialMemoryGate.AdmissionMode.REFUSED, result.mode)
        assertEquals(DirectSerialMemoryGate.Reason.SYSTEM, result.final.reason)
        assertEquals(1, result.polls)
    }

    @Test fun systemThresholdStillOverridesThe96MiBReserveInSingleMode() = runBlocking {
        val result = DirectSerialMemoryGate({ sample(free = 329, threshold = 150) }, { true }, {})
            .admit(pause = {})
        assertEquals(DirectSerialMemoryGate.AdmissionMode.REFUSED, result.mode)
    }

    @Test fun cancellationDuringPollPreventsMoreReads() = runBlocking {
        var reads = 0; var stopped = false
        val gate = DirectSerialMemoryGate({ reads++; sample(free = 270) }, { true }, {
            if (stopped) throw CancellationException("stop")
        })
        try {
            gate.admit(pause = { stopped = true })
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            assertEquals(2, reads)
        }
    }
}
