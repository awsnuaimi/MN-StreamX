package mnstudio.apps.mnstreamx.ui.component.player

import androidx.media3.common.Player
import mnstudio.apps.mnstreamx.domain.caption.CaptionStopOrigin
import org.junit.Assert.*
import org.junit.Test

class CaptionPlaybackGateTest {
    private fun CaptionPlaybackGate.reason(state: Int, media: String? = "channel:attempt1",
        lifecycle: Boolean = true, playing: Boolean = true, audio: Boolean = true,
        player: Boolean = true, channel: String? = "channel") =
        stopReason(lifecycle, player, audio, playing, state, media, channel)

    @Test fun startupBufferingDoesNotConsumeAnAudioDependentTrialBeforeThePlayerIsReady() {
        val gate = CaptionPlaybackGate()
        repeat(40) { assertEquals(CaptionStopOrigin.PLAYER_NOT_READY, gate.reason(Player.STATE_BUFFERING)) }
        assertNull(gate.reason(Player.STATE_READY))
    }
    @Test fun rebufferingTheReadyMediaRetainsTheExistingCaptionBinding() {
        val gate = CaptionPlaybackGate()
        assertNull(gate.reason(Player.STATE_READY))
        repeat(40) { assertNull(gate.reason(Player.STATE_BUFFERING)) }
        assertNull(gate.reason(Player.STATE_READY))
    }
    @Test fun aNewMediaAttemptCannotInheritTheOldAttemptsReadiness() {
        val gate = CaptionPlaybackGate()
        assertNull(gate.reason(Player.STATE_READY))
        assertEquals(CaptionStopOrigin.PLAYER_NOT_READY, gate.reason(Player.STATE_BUFFERING, "channel:attempt2"))
        assertNull(gate.reason(Player.STATE_READY, "channel:attempt2"))
    }
    @Test fun pauseAndLifecycleStopRequireNewReadinessBeforeRestarting() {
        val gate = CaptionPlaybackGate()
        assertNull(gate.reason(Player.STATE_READY))
        assertEquals(CaptionStopOrigin.PLAYER_PAUSED, gate.reason(Player.STATE_READY, playing = false))
        assertEquals(CaptionStopOrigin.PLAYER_NOT_READY, gate.reason(Player.STATE_BUFFERING))
        assertNull(gate.reason(Player.STATE_READY))
        assertEquals(CaptionStopOrigin.LIFECYCLE_STOPPED, gate.reason(Player.STATE_READY, lifecycle = false))
        assertEquals(CaptionStopOrigin.PLAYER_NOT_READY, gate.reason(Player.STATE_BUFFERING))
    }
    @Test fun idleAndEndedPlayersCannotStartOrRetainNativeWorkers() {
        val gate = CaptionPlaybackGate()
        assertNull(gate.reason(Player.STATE_READY))
        assertEquals(CaptionStopOrigin.PLAYER_IDLE, gate.reason(Player.STATE_IDLE))
        assertEquals(CaptionStopOrigin.PLAYER_NOT_READY, gate.reason(Player.STATE_BUFFERING))
        assertEquals(CaptionStopOrigin.PLAYER_ENDED, gate.reason(Player.STATE_ENDED))
    }
    @Test fun unrelatedOrMissingMediaAndMissingAudioRemainRejected() {
        val gate = CaptionPlaybackGate()
        assertEquals(CaptionStopOrigin.MEDIA_MISMATCH, gate.reason(Player.STATE_READY, "other:attempt"))
        assertEquals(CaptionStopOrigin.MEDIA_MISSING, gate.reason(Player.STATE_READY, media = null))
        assertEquals(CaptionStopOrigin.MEDIA_MISMATCH, gate.reason(Player.STATE_READY, channel = null))
        assertEquals(CaptionStopOrigin.AUDIO_MISSING, gate.reason(Player.STATE_READY, audio = false))
        assertEquals(CaptionStopOrigin.PLAYER_MISSING, gate.reason(Player.STATE_READY, player = false))
    }
    @Test fun replacingThePlayerOrTapUsesANewGateAndDoesNotInheritReadiness() {
        assertNull(CaptionPlaybackGate().reason(Player.STATE_READY))
        assertEquals(CaptionStopOrigin.PLAYER_NOT_READY, CaptionPlaybackGate().reason(Player.STATE_BUFFERING))
    }

    @Test fun bindingDisposalReportsChangedKeysWithoutSendingIdentifiers() {
        val player = Any()
        val audio = Any()
        val lifecycle = Any()
        val model = Any()
        fun key(p: Any = player, a: Any = audio, c: String = "current", l: Any = lifecycle, m: Any = model) =
            CaptionBindingIdentity(p, a, c, l, m)
        val before = key()
        assertEquals(CaptionStopOrigin.BINDING_DISPOSED, before.stopOrigin(before))
        assertEquals(CaptionStopOrigin.BINDING_CHANNEL_CHANGED, before.stopOrigin(key(p = Any(), c = "other")))
        assertEquals(CaptionStopOrigin.BINDING_PLAYER_CHANGED, before.stopOrigin(key(p = Any())))
        assertEquals(CaptionStopOrigin.BINDING_AUDIO_CHANGED, before.stopOrigin(key(a = Any())))
        assertEquals(CaptionStopOrigin.BINDING_LIFECYCLE_CHANGED, before.stopOrigin(key(l = Any())))
        assertEquals(CaptionStopOrigin.BINDING_MODEL_CHANGED, before.stopOrigin(key(m = Any())))
        for (origin in CaptionStopOrigin.entries) assertEquals(origin, CaptionStopOrigin.fromCode(origin.code))
    }
}
