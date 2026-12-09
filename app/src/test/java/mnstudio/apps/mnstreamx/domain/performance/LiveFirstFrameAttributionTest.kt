package mnstudio.apps.mnstreamx.domain.performance

import org.junit.Assert.*
import org.junit.Test

class LiveFirstFrameAttributionTest {
    @Test fun fortyEightSettingsCombinationsKeepPermissionAndResourceGuards() {
        var count = 0
        val low = BufferResources(300 * BufferResources.MIB, 64 * BufferResources.MIB, false, 64 * BufferResources.MIB)
        for (format in LiveFormatPreferenceMode.entries) for (buffer in LiveBufferPreferenceMode.entries)
            for (fallback in listOf(false, true)) for (reconnect in listOf(false, true)) {
                val prefs = LiveStabilityPreferences(format, buffer, fallback, reconnect)
                assertEquals(prefs, LiveStabilityPreferencesCodec.decode(LiveStabilityPreferencesCodec.encode(prefs)))
                assertEquals(fallback && reconnect, prefs.canFallback)
                val policy = LiveFormatPolicy(LiveStreamFormatHint.TS, LiveFormatCapabilities.TS_ONLY,
                    null, manual = format.preferredFormat(), fallbackEnabled = prefs.canFallback)
                assertEquals(LiveStreamFormatHint.TS, policy.prepare(LiveFormatCapabilities.TS_ONLY, false, true) { true })
                val decision = AdaptiveBufferDecision.select(true, null, low, buffer.manualProfile())
                assertEquals(LiveBufferProfile.NORMAL, decision.profile())
                count++
            }
        assertEquals(48, count)
    }

    @Test fun oldFramesAndFramesWithoutBytesCannotCompleteTheAttempt() {
        val recorder = PerformanceRecorder { 1_000_000_000L }
        val trace = LiveStartupTrace(recorder)
        assertFalse(trace.acceptFirstFrame(true, 101, 100))
        trace.networkBytes(101)
        assertFalse(trace.acceptFirstFrame(true, 100, 100))
        assertFalse(trace.acceptFirstFrame(false, 101, 100))
        assertFalse(trace.acceptFirstFrame(true, 99, 100))
        assertTrue(trace.acceptFirstFrame(true, 102, 100))
        assertFalse(trace.acceptFirstFrame(true, 103, 100))
        trace.close()
        val row = recorder.snapshot().single { it.stage == PerformanceStage.LIVE_ATTEMPT_FIRST_FRAME }
        assertEquals(1, row.complete)
        assertEquals(1, row.samples)
    }

    @Test fun rapidSelectionsCannotCompleteRetiredTraces() {
        var now = 0L
        val recorder = PerformanceRecorder { now }
        var old: LiveStartupTrace? = null
        repeat(100) { i ->
            val trace = LiveStartupTrace(recorder)
            old?.let { assertFalse(it.acceptFirstFrame(true, 100L + i, 0)) }
            trace.networkBytes(100L + i)
            assertFalse(trace.acceptFirstFrame(false, 100L + i, 0))
            now += 1_000_000L
            assertTrue(trace.acceptFirstFrame(true, 100L + i, 0))
            trace.close()
            old = trace
        }
        val row = recorder.snapshot().single { it.stage == PerformanceStage.LIVE_ATTEMPT_FIRST_FRAME }
        assertEquals(32, row.samples)
        assertEquals(32, row.complete)
    }

    @Test fun cancelledAttemptsNeverAcceptLateFramesEvenAfterReceivingBytes() {
        val trace = LiveStartupTrace(PerformanceRecorder { 0 })
        trace.networkBytes(1)
        trace.close(PerformanceOutcome.CANCELLED)
        assertFalse(trace.acceptFirstFrame(true, 100, 0))
    }
}
