package mnstudio.apps.mnstreamx.player

import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import mnstudio.apps.mnstreamx.domain.diagnostics.LiveRuntimeFault
import mnstudio.apps.mnstreamx.domain.diagnostics.LiveRuntimeFaults
import mnstudio.apps.mnstreamx.domain.diagnostics.LiveRuntimeState

/** Callback-time observation, not a reconstruction of decoder failure or the root cause. */
@androidx.annotation.OptIn(UnstableApi::class)
internal object LiveRuntimeFaultRecorder {
    fun record(error: PlaybackException, player: ExoPlayer, boundedRetry: Boolean = false) {
        if (error.errorCode != PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK) return
        // The player may already have cleared its tracks on error. Keep recording best-effort.
        try {
            val tracks = player.currentTracks
            val state = when (player.playbackState) {
                Player.STATE_IDLE -> LiveRuntimeState.IDLE
                Player.STATE_BUFFERING -> LiveRuntimeState.BUFFERING
                Player.STATE_READY -> LiveRuntimeState.READY
                Player.STATE_ENDED -> LiveRuntimeState.ENDED
                else -> LiveRuntimeState.UNKNOWN
            }
            LiveRuntimeFaults.record(LiveRuntimeFault(System.currentTimeMillis(), LiveRuntimeFaults.cause(error.cause),
                state, player.totalBufferedDuration, player.isPlaying, player.isLoading,
                tracks.isTypeSelected(C.TRACK_TYPE_VIDEO), tracks.isTypeSelected(C.TRACK_TYPE_AUDIO),
                player.videoDecoderCounters != null, LiveRuntimeFaults.codec(player.videoFormat?.sampleMimeType),
                LiveRuntimeFaults.site(error.cause), boundedRetry))
        } catch (_: RuntimeException) {
            LiveRuntimeFaults.record(LiveRuntimeFault(System.currentTimeMillis(), LiveRuntimeFaults.cause(error.cause),
                LiveRuntimeState.UNKNOWN, null, false, false, false, false, false, LiveRuntimeFaults.codec(null),
                LiveRuntimeFaults.site(error.cause), boundedRetry))
        }
    }
}
