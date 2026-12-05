package mnstudio.apps.mnstreamx.player.controller

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer

@androidx.annotation.OptIn(UnstableApi::class)
class PlayerController(context: Context) {
    private val manager = ExoPlayerManager(context.applicationContext)
    internal val stabilityMemory by lazy {
        mnstudio.apps.mnstreamx.data.diagnostics.DeviceStabilityMemory.forApp(context.applicationContext)
    }
    val player: ExoPlayer? get() = manager.player

    fun configureCaptionAudio(tap: mnstudio.apps.mnstreamx.player.caption.CaptionAudioTap?) = manager.configureCaptionAudio(tap)
    fun initialize() = manager.initialize()
    fun playUrl(
        url: String,
        mediaId: String = "",
        title: String? = null,
        playWhenReady: Boolean = true,
        onHttpOpen: () -> Unit = {}
    ) = manager.play(url, mediaId, title, playWhenReady, onHttpOpen)

    internal fun playUrl(
        url: String,
        mediaId: String,
        title: String?,
        playWhenReady: Boolean,
        bufferAttempt: LiveBufferAttempt,
        transferMeter: mnstudio.apps.mnstreamx.domain.performance.LiveTransferMeter? = null,
        onHttpOpen: () -> Unit
    ) = manager.play(url, mediaId, title, playWhenReady, bufferAttempt, onHttpOpen, transferMeter)

    fun pause() = manager.pause()
    fun resume() = manager.resume()
    fun stop() = manager.stop()
    internal fun retireAttempt(outcome: mnstudio.apps.mnstreamx.domain.performance.PerformanceOutcome =
        mnstudio.apps.mnstreamx.domain.performance.PerformanceOutcome.CANCELLED) = manager.retireAttempt(outcome)
    fun release() = manager.release()
    fun isPlaying(): Boolean = manager.isPlaying()
}