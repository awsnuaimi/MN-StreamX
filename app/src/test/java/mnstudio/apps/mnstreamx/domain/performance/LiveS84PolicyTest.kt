package mnstudio.apps.mnstreamx.domain.performance

import mnstudio.apps.mnstreamx.domain.diagnostics.LiveRuntimeFaults
import mnstudio.apps.mnstreamx.domain.diagnostics.LiveRuntimeSite
import mnstudio.apps.mnstreamx.domain.model.LiveRecoveryPhase
import mnstudio.apps.mnstreamx.player.recovery.LiveRuntimeRetryBudget
import org.junit.Assert.*
import org.junit.Test

class LiveS84PolicyTest {
    private val target = LiveBufferStarvationGuard.TARGET_BYTES
    private val body = LiveTransportDetail(bodyActive = true, openGapMs = 3_000)
    private fun sample(guard: LiveBufferStarvationGuard, now: Long, decision: Long = now,
        allowed: Boolean = true, established: Boolean = true, format: LiveStreamFormatHint = LiveStreamFormatHint.TS,
        position: Long = 100, buffer: Long = 500, buffering: Boolean = true, playing: Boolean = false,
        loading: Boolean = false, allocated: Int = target, shouldLoad: Boolean = false,
        loadBuffer: Long? = 500, transport: LiveTransportDetail? = body) =
        guard.sample(now, format, allowed, established, position, buffer, buffering, playing, loading,
            LiveLoadObservation(decision, allocated, shouldLoad, loadBuffer), transport)

    @Test fun onlyPlainIllegalStateWithAllEligibilityGatesCanClaimOneRetry() {
        for (mask in 0 until 64) {
            val budget = LiveRuntimeRetryBudget()
            fun bit(i: Int) = mask and (1 shl i) != 0
            assertEquals(mask == 63, budget.claim(1004, bit(0), IllegalStateException(), bit(1),
                bit(2), bit(3), bit(4), bit(5), null))
        }
        val budget = LiveRuntimeRetryBudget()
        fun claim(code: Int = 1004, cause: Throwable? = IllegalStateException(), http: Int? = null) =
            budget.claim(code, true, cause, true, true, true, true, true, http)
        listOf(401, 403, 429, 458, 500).forEach { assertFalse(claim(http = it)) }
        listOf(null, IllegalArgumentException(), OutOfMemoryError(), SecurityException(),
            IllegalStateException(SecurityException()), IllegalStateException(java.io.IOException()),
            object : IllegalStateException() {}).forEach { assertFalse(claim(cause = it)) }
        assertFalse(claim(code = 2002)); assertTrue(claim()); repeat(100) { assertFalse(claim()) }
        budget.reset(); assertTrue(claim())
    }

    @Test fun starvationNeedsThreeAdjacentSamplesAndTwoDistinctLoadDecisions() {
        val g = LiveBufferStarvationGuard()
        assertFalse(sample(g, 0)); assertFalse(sample(g, 1_000, decision = 0))
        assertFalse(sample(g, 2_000, decision = 0)); assertTrue(sample(g, 3_000))
        g.accepted(); g.reset(); repeat(100) { assertFalse(sample(g, 4_000L + it * 1_000)) }
    }

    @Test fun noStarvationClaimFromStaleOrPartialEvidence() {
        val g = LiveBufferStarvationGuard()
        val invalid: List<(Long) -> Boolean> = listOf(
            { sample(g, it, allowed = false) }, { sample(g, it, established = false) },
            { sample(g, it, format = LiveStreamFormatHint.HLS) }, { sample(g, it, buffer = 120_001) },
            { sample(g, it, buffer = 1_001) }, { sample(g, it, buffering = false) },
            { sample(g, it, playing = true) }, { sample(g, it, loading = true) },
            { sample(g, it, allocated = target - 1) }, { sample(g, it, shouldLoad = true) },
            { sample(g, it, loadBuffer = null) }, { sample(g, it, loadBuffer = 2_001) },
            { sample(g, it, decision = it - 2_501) }, { sample(g, it, decision = it + 1) },
            { sample(g, it, transport = null) }, { sample(g, it, transport = body.copy(bodyActive = false)) },
            { sample(g, it, transport = body.copy(pendingReads = 1)) },
            { sample(g, it, transport = body.copy(openGapMs = 1_999)) })
        invalid.forEachIndexed { index, bad ->
            g.reset(); val start = index * 10_000L
            assertFalse(sample(g, start)); assertFalse(sample(g, start + 1_000))
            assertFalse(bad(start + 2_000)); assertFalse(sample(g, start + 3_000))
            assertFalse(sample(g, start + 4_000)); assertTrue(sample(g, start + 5_000))
        }
        g.reset(); assertFalse(sample(g, 0)); assertFalse(sample(g, 1_000))
        assertFalse(sample(g, 2_000, position = 101)); assertFalse(sample(g, 5_000, position = 101))
    }

    @Test fun allocatorAuditIsBoundedAndDoesNotInterpretPositiveBytesAsLeak() {
        val a = LiveAllocatorLifecycle()
        repeat(100) { a.firstLoad(it * 64); a.reset(target, if (it % 2 == 0) 0 else 64) }
        a.firstLoad(-1); a.reset(-1, 0)
        assertEquals(100, a.snapshot().starts); assertEquals(100, a.snapshot().resets)
        assertEquals(50, a.snapshot().afterNonzero); assertEquals(64, a.snapshot().afterMaxBytes)
        assertEquals(99 * 64, a.snapshot().firstLoadMaxBytes)
    }

    @Test fun failedIdleIsSeparatedFromObservedOutputAndFrozenWhenFinished() {
        var now = 0L
        val session = LivePlaybackHealthSession(nowMs = { now })
        session.newTransferAttempt(); session.playbackAdvanced()
        session.sampleStream(0, 10_000, true, false, false, null)
        now = 1_000; session.sampleStream(1_000, 10_000, true, false, false, null)
        session.buffering(); now = 5_000; session.error()
        session.recoveryChanged(LiveRecoveryPhase.FAILED)
        now = 5_100; session.recoveryChanged(LiveRecoveryPhase.FAILED)
        now = 605_000
        assertEquals(600_000L, session.snapshot().terminalIdleMs)
        assertEquals(4_000L, session.snapshot().interruptionElapsedMs)
        assertEquals(1_000L, session.snapshot().streamDetail!!.observedMs)
        session.finish(); now = 999_000
        assertEquals(605_000L, session.snapshot().durationMs)
        assertEquals(600_000L, session.snapshot().terminalIdleMs)
    }

    @Test fun totalInterruptionTimeSurvivesDetailEvictionAndTerminalBeforeFirstFrame() {
        var now = 0L
        val s = LivePlaybackHealthSession(nowMs = { now })
        s.playbackAdvanced()
        repeat(100) { s.buffering(); now += 1_000; s.bufferEnded(); s.playbackAdvanced(); now += 100 }
        assertEquals(6, s.snapshot().interruptions.size)
        assertEquals(100_000L, s.snapshot().interruptionElapsedMs)
        val neverPlayed = LivePlaybackHealthSession(nowMs = { now })
        neverPlayed.recoveryChanged(LiveRecoveryPhase.FAILED); now += 30_000
        assertEquals(30_000L, neverPlayed.snapshot().terminalIdleMs)
        neverPlayed.newTransferAttempt(); now += 10_000
        assertEquals(30_000L, neverPlayed.snapshot().terminalIdleMs)
    }

    @Test fun longSelectionRetainsTimingAfterEviction() {
        var now = 0L
        val r = LivePlaybackHealthRecorder { now }
        val s = r.begin(); s.playbackAdvanced()
        s.sampleStream(0, 10_000, true, false, false, null)
        now = 1_000; s.sampleStream(1_000, 10_000, true, false, false, null)
        s.recoveryChanged(LiveRecoveryPhase.FAILED); now += 1_800_000; s.finish()
        repeat(8) { r.begin().finish() }
        val entry = r.longSnapshot().single()
        assertEquals(1_800_000L, entry.terminalIdleMs); assertEquals(1_000L, entry.observedMs)
    }

    @Test fun throwSiteClassificationExportsOnlyAllowlistedCategory() {
        val error = IllegalStateException("private URL or credential")
        fun site(name: String): LiveRuntimeSite {
            error.stackTrace = arrayOf(StackTraceElement(name, "privateMethod", "secret.kt", 42))
            return LiveRuntimeFaults.site(error)
        }
        assertEquals(LiveRuntimeSite.LOAD_CONTROL, site("androidx.media3.exoplayer.DefaultLoadControl"))
        assertEquals(LiveRuntimeSite.CODEC, site("androidx.media3.exoplayer.mediacodec.MediaCodecRenderer"))
        assertEquals(LiveRuntimeSite.APP, site("mnstudio.apps.mnstreamx.Example"))
        assertEquals(LiveRuntimeSite.OTHER, site("private.server.credential"))
        error.stackTrace = arrayOf(StackTraceElement("androidx.media3.common.util.Assertions", "checkState", "Assertions.java", 1),
            StackTraceElement("androidx.media3.exoplayer.ExoPlayerImplInternal", "doSomeWork", "Player.java", 2))
        assertEquals(LiveRuntimeSite.PLAYER, LiveRuntimeFaults.site(error))
        assertEquals(LiveRuntimeSite.UNKNOWN, LiveRuntimeFaults.site(null))
    }
}
