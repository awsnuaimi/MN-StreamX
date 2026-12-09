package mnstudio.apps.mnstreamx.player.controller

import android.app.ActivityManager
import android.content.Context
import mnstudio.apps.mnstreamx.domain.performance.AdaptiveBufferDecision
import mnstudio.apps.mnstreamx.domain.performance.BufferResources
import mnstudio.apps.mnstreamx.domain.performance.LiveBufferProfile
import mnstudio.apps.mnstreamx.domain.performance.StabilityIdentity
import mnstudio.apps.mnstreamx.domain.performance.StabilityRecommendation
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer

@androidx.annotation.OptIn(UnstableApi::class)
class PlayerController(context: Context) {
    private val appContext = context.applicationContext
    private val manager = ExoPlayerManager(appContext)
    private val stabilitySettings = mnstudio.apps.mnstreamx.data.datastore.DeviceLiveStabilitySettings.forApp(appContext)
    internal fun stabilityPreferences() = try { stabilitySettings.read() } catch (_: RuntimeException) {
        mnstudio.apps.mnstreamx.domain.performance.LiveStabilityPreferences()
    }
    // Starts the existing IO worker early, without blocking player initialization.
    internal val stabilityMemory = mnstudio.apps.mnstreamx.data.diagnostics.DeviceStabilityMemory.forApp(appContext)
    internal val formatMemory = mnstudio.apps.mnstreamx.data.diagnostics.DeviceLiveFormatMemory.forApp(appContext)
    private val activityManager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager

    internal fun bufferDecision(identity: StabilityIdentity?, manual: LiveBufferProfile? = null): AdaptiveBufferDecision {
        val learned = identity?.let(stabilityMemory::lookup)
        val adaptive = if (manual != null) manual != LiveBufferProfile.NORMAL else
            learned?.recommendation in setOf(StabilityRecommendation.HIGH, StabilityRecommendation.MAXIMUM)
        return AdaptiveBufferDecision.select(identity != null, learned, if (adaptive) resources() else null, manual)
    }

    internal fun checkBufferMemory(decision: AdaptiveBufferDecision) {
        if (decision.profile() != LiveBufferProfile.NORMAL) decision.checkResources(resources())
    }

    private fun resources(): BufferResources? = try {
        activityManager?.let { manager ->
            val info = ActivityManager.MemoryInfo()
            manager.getMemoryInfo(info)
            val runtime = Runtime.getRuntime()
            BufferResources(info.availMem, info.threshold, info.lowMemory,
                runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory()))
        }
    } catch (_: RuntimeException) { null }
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
        onFirstFrame: () -> Unit = {},
        onHttpOpen: () -> Unit
    ) = manager.play(url, mediaId, title, playWhenReady, bufferAttempt, onHttpOpen, transferMeter, onFirstFrame)

    fun pause() = manager.pause()
    fun resume() = manager.resume()
    fun stop() = manager.stop()
    internal fun retireAttempt(outcome: mnstudio.apps.mnstreamx.domain.performance.PerformanceOutcome =
        mnstudio.apps.mnstreamx.domain.performance.PerformanceOutcome.CANCELLED) = manager.retireAttempt(outcome)
    fun release() = manager.release()
    fun isPlaying(): Boolean = manager.isPlaying()
}
