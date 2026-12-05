package mnstudio.apps.mnstreamx.ui.component.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue

/** Publish a tap only after its renderer configuration has completed for this session owner. */
@Composable
internal fun <T : Any> rememberInstalledCaptionAudio(owner: Any, requested: T?, install: (T?) -> Unit): T? {
    var installed by remember(owner) { mutableStateOf<T?>(null) }
    val configure by rememberUpdatedState(install)
    LaunchedEffect(owner, requested) {
        installed = null
        configure(requested)
        installed = requested
    }
    return requested?.takeIf { it === installed }
}