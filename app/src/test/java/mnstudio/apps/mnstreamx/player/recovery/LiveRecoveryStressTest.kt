package mnstudio.apps.mnstreamx.player.recovery

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import mnstudio.apps.mnstreamx.domain.model.LiveRecoveryPhase
import mnstudio.apps.mnstreamx.domain.performance.*
import org.junit.Assert.*
import org.junit.Test

/** Virtual time: no provider credentials, sockets or actual video. */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveRecoveryStressTest {
    @Test fun twentyMinuteOfflineWaitCanRecoverOnValidatedNetworkReturn() = runTest {
        var attempts = 0
        var online = false
        lateinit var recovery: LiveRecoveryController
        recovery = LiveRecoveryController(this, {}, {
            attempts++
            if (online) recovery.playbackAdvanced() else recovery.error(true)
        }, { recovery.error(true) }, { true }, { testScheduler.currentTime })
        recovery.reset()
        recovery.networkChanged(PlaybackConnection.Offline)
        recovery.error(true)
        advanceTimeBy(20 * 60_000L); runCurrent()
        // Bounded probes also cover a lost Android return callback; no infinite tight retry loop.
        assertTrue(attempts in 1..81)
        val previous = attempts
        online = true
        recovery.networkChanged(PlaybackConnection.Online(1L, true))
        advanceTimeBy(2_000L); runCurrent()
        assertEquals(previous + 1, attempts)
        assertEquals(LiveRecoveryPhase.NONE, recovery.state.phase)
        recovery.close()
    }

    @Test fun twentyMinuteMaintenanceDoesNotExhaustAttempts() = runTest {
        var attempts = 0
        lateinit var recovery: LiveRecoveryController
        recovery = LiveRecoveryController(this, {}, {
            attempts++
            if (testScheduler.currentTime < 20 * 60_000L) recovery.error(true)
            else recovery.playbackAdvanced()
        }, { recovery.error(true) }, { true }, { testScheduler.currentTime })
        recovery.reset()
        recovery.networkChanged(PlaybackConnection.Online(1L, true))
        recovery.error(true)
        advanceTimeBy(20 * 60_000L + 60_000L); runCurrent()
        assertTrue(attempts >= 40)
        assertEquals(LiveRecoveryPhase.NONE, recovery.state.phase)
        assertEquals(0, recovery.state.attempt)
        recovery.close()
    }

    @Test fun hundredRetiredSelectionsCannotRunTheirScheduledRetry() = runTest {
        var attempts = 0
        val recovery = LiveRecoveryController(this, {}, { attempts++ }, {}, { true }, { testScheduler.currentTime })
        repeat(100) {
            recovery.reset(); recovery.error(true)
            advanceTimeBy(25L); runCurrent()
            recovery.close()
        }
        advanceTimeBy(60_000L); runCurrent()
        assertEquals(0, attempts)
        assertEquals(LiveRecoveryPhase.NONE, recovery.state.phase)
    }

    @Test fun formatSelectionAndRecoveryRespectAuthorization() = runTest {
        val ts = LiveStreamFormatHint.TS; val hls = LiveStreamFormatHint.HLS
        val caps = LiveFormatCapabilities.BOTH
        val policy = LiveFormatPolicy(ts, caps, null)
        val attempted = mutableListOf<LiveStreamFormatHint>()
        val recovery = LiveRecoveryController(this, {}, {
            attempted += policy.prepare(caps, automatic = true, validated = true) { true }
        }, {}, { true }, { testScheduler.currentTime })
        recovery.reset()
        recovery.networkChanged(PlaybackConnection.Online(1L, true))
        fun contentError() {
            policy.error(LiveFormatReason.CONTENT, true, null, 0, true, true, testScheduler.currentTime)
            recovery.error(true)
        }
        contentError(); advanceTimeBy(1_000L); runCurrent()
        assertEquals(listOf(ts), attempted)
        contentError(); advanceTimeBy(3_000L); runCurrent()
        assertEquals(listOf(ts, hls), attempted)
        assertEquals(1, policy.snapshot().switches)
        policy.error(null, false, 401, 0, true, true, testScheduler.currentTime)
        recovery.error(false)
        advanceTimeBy(120_000L); runCurrent()
        assertEquals(2, attempted.size)
        assertEquals(LiveRecoveryPhase.FAILED, recovery.state.phase)
        recovery.close()
    }

    @Test fun networkChangesCannotSkipRetryAfterOrRestartWhenAutoReconnectIsDisabled() = runTest {
        var attempts = 0
        var reconnect = true
        val recovery = LiveRecoveryController(this, {}, { attempts++ }, {}, { true },
            { testScheduler.currentTime }, autoReconnect = { reconnect })
        recovery.reset()
        recovery.networkChanged(PlaybackConnection.Online(1L, true))
        recovery.error(true, retryAfterMs = 120_000L)
        repeat(100) { index ->
            recovery.networkChanged(PlaybackConnection.Offline)
            recovery.networkChanged(PlaybackConnection.Online(index + 2L, true))
            advanceTimeBy(1_000L); runCurrent()
        }
        assertEquals(0, attempts)
        advanceTimeBy(20_000L); runCurrent()
        assertEquals(1, attempts)
        recovery.reset(); reconnect = false; recovery.error(true)
        advanceTimeBy(60_000L); runCurrent()
        assertEquals(1, attempts)
        assertEquals(LiveRecoveryPhase.FAILED, recovery.state.phase)
        recovery.close()
    }
}
