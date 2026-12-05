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
import mnstudio.apps.mnstreamx.player.caption.*
import mnstudio.apps.mnstreamx.viewmodel.CaptionViewModel

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun rememberCaptionBinding(player: ExoPlayer?, audio: CaptionAudioTap?, channelId: String?,
    settings: CaptionSettings, model: CaptionViewModel): EmbeddedCaptions? {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val selection = remember(player) { player?.let(::EmbeddedCaptions) }
    DisposableEffect(selection) { onDispose { selection?.close() } }
    LaunchedEffect(selection, settings.mode, settings.target) { selection?.apply(settings) }
    val epoch by audio?.epoch?.collectAsState() ?: remember { mutableStateOf(0L) }
    val metadataEpoch by audio?.languageEpoch?.collectAsState() ?: remember { mutableStateOf(0L) }
    val languageRevision = if (settings.source == "auto" &&
        settings.translationBackend != TranslationBackend.OFFLINE_POLISH_VOSK) metadataEpoch else 0L
    val sync by rememberUpdatedState(newValue = {
            val media = player?.currentMediaItem?.mediaId
            val ready = player?.playWhenReady == true &&
                player.playbackState in listOf(Player.STATE_READY, Player.STATE_BUFFERING) && media != null &&
                channelId != null && media.startsWith("$channelId:") &&
                lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            model.bind(if (ready) audio else null, if (ready) "$media:$epoch:$languageRevision" else null)
    })
    // Epoch changes update the key directly. Recreating the listener used to bind null first,
    // cancelling native initialization even when the channel/player had not changed.
    DisposableEffect(player, audio, channelId, lifecycle, model) {
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) = sync()
        }
        val observer = LifecycleEventObserver { _, _ -> sync() }
        player?.addListener(listener); lifecycle.addObserver(observer); sync()
        onDispose { player?.removeListener(listener); lifecycle.removeObserver(observer); model.bind(null, null) }
    }
    LaunchedEffect(player, audio, channelId, epoch, languageRevision, lifecycle, model) { sync() }
    return selection
}