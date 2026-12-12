package mnstudio.apps.mnstreamx.ui.component.player

import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import mnstudio.apps.mnstreamx.domain.model.CaptionSettings
import mnstudio.apps.mnstreamx.domain.model.TranslationBackend
import mnstudio.apps.mnstreamx.domain.caption.CaptionStopOrigin
import mnstudio.apps.mnstreamx.player.caption.*
import mnstudio.apps.mnstreamx.viewmodel.CaptionViewModel

/** Compare only within this composition. No identifiers or player references enter the report. */
internal class CaptionBindingIdentity(private val player: Any?, private val audio: Any?,
    private val channelId: String?, private val lifecycle: Any, private val model: Any) {
    fun stopOrigin(next: CaptionBindingIdentity): CaptionStopOrigin = when {
        channelId != next.channelId -> CaptionStopOrigin.BINDING_CHANNEL_CHANGED
        player !== next.player -> CaptionStopOrigin.BINDING_PLAYER_CHANGED
        audio !== next.audio -> CaptionStopOrigin.BINDING_AUDIO_CHANGED
        lifecycle !== next.lifecycle -> CaptionStopOrigin.BINDING_LIFECYCLE_CHANGED
        model !== next.model -> CaptionStopOrigin.BINDING_MODEL_CHANGED
        else -> CaptionStopOrigin.BINDING_DISPOSED
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun rememberCaptionBinding(player: ExoPlayer?, audio: CaptionAudioTap?, channelId: String?,
    settings: CaptionSettings, model: CaptionViewModel): EmbeddedCaptions? {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val gate = remember(player, audio, channelId, lifecycle) { CaptionPlaybackGate() }
    val selection = remember(player) { player?.let(::EmbeddedCaptions) }
    DisposableEffect(selection) { onDispose { selection?.close() } }
    LaunchedEffect(selection, settings.mode, settings.target) { selection?.apply(settings) }
    val epoch by audio?.epoch?.collectAsState() ?: remember { mutableStateOf(0L) }
    val metadataEpoch by audio?.languageEpoch?.collectAsState() ?: remember { mutableStateOf(0L) }
    val languageRevision = if (settings.source == "auto" &&
        settings.translationBackend != TranslationBackend.OFFLINE_POLISH_VOSK) metadataEpoch else 0L
    val sync by rememberUpdatedState(newValue = {
            val media = player?.currentMediaItem?.mediaId
            val stop = gate.stopReason(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED),
                player != null, audio != null, player?.playWhenReady == true,
                player?.playbackState ?: Player.STATE_IDLE, media, channelId)
            model.bind(if (stop == null) audio else null,
                if (stop == null) "$media:$epoch:$languageRevision" else null, stop ?: CaptionStopOrigin.INPUT_REBOUND)
    })
    // Epoch changes update the key directly. Recreating the listener used to bind null first,
    // cancelling native initialization even when the channel/player had not changed.
    val identity = remember(player, audio, channelId, lifecycle, model) {
        CaptionBindingIdentity(player, audio, channelId, lifecycle, model)
    }
    val currentIdentity by rememberUpdatedState(identity)
    DisposableEffect(identity) {
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) = sync()
        }
        val observer = LifecycleEventObserver { _, _ -> sync() }
        player?.addListener(listener); lifecycle.addObserver(observer); sync()
        onDispose {
            player?.removeListener(listener); lifecycle.removeObserver(observer)
            model.bind(null, null, identity.stopOrigin(currentIdentity))
        }
    }
    LaunchedEffect(player, audio, channelId, epoch, languageRevision, lifecycle, model) { sync() }
    return selection
}
