package mnstudio.apps.mnstreamx.ui.component.player

import androidx.media3.common.Player
import mnstudio.apps.mnstreamx.domain.caption.CaptionStopOrigin

/** Local binding state only; media IDs never leave the UI or enter diagnostics.
 * Cold BUFFERING is not audio readiness. Once READY, preserve the same binding during rebuffering. */
internal class CaptionPlaybackGate {
    private var readyMedia: String? = null

    fun stopReason(lifecycleStarted: Boolean, playerPresent: Boolean, audioPresent: Boolean,
        playWhenReady: Boolean, playbackState: Int, mediaId: String?, channelId: String?): CaptionStopOrigin? {
        val reason = when {
            !lifecycleStarted -> CaptionStopOrigin.LIFECYCLE_STOPPED
            !playerPresent -> CaptionStopOrigin.PLAYER_MISSING
            !audioPresent -> CaptionStopOrigin.AUDIO_MISSING
            !playWhenReady -> CaptionStopOrigin.PLAYER_PAUSED
            playbackState == Player.STATE_IDLE -> CaptionStopOrigin.PLAYER_IDLE
            playbackState == Player.STATE_ENDED -> CaptionStopOrigin.PLAYER_ENDED
            playbackState != Player.STATE_READY && playbackState != Player.STATE_BUFFERING -> CaptionStopOrigin.PLAYER_NOT_READY
            mediaId == null -> CaptionStopOrigin.MEDIA_MISSING
            channelId == null || !mediaId.startsWith("$channelId:") -> CaptionStopOrigin.MEDIA_MISMATCH
            playbackState == Player.STATE_BUFFERING && readyMedia != mediaId -> CaptionStopOrigin.PLAYER_NOT_READY
            else -> null
        }
        if (reason != null) readyMedia = null
        else if (playbackState == Player.STATE_READY) readyMedia = mediaId
        return reason
    }
}