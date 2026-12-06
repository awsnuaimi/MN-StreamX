package mnstudio.apps.mnstreamx.domain.caption

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel

/** Bounded FIFO: short bursts keep their order; sustained overload drops the oldest audio. */
internal object CaptionAudioBuffer {
    const val POLISH_CAPACITY = 6

    fun latest(): Channel<AudioWindow> = Channel(1, BufferOverflow.DROP_OLDEST)

    fun polish(onUndelivered: ((AudioWindow) -> Unit)? = null): Channel<AudioWindow> =
        Channel(POLISH_CAPACITY, BufferOverflow.DROP_OLDEST, onUndeliveredElement = onUndelivered)
    const val DIRECT_CAPACITY = 8
    fun direct(onUndelivered: (AudioWindow) -> Unit): Channel<AudioWindow> =
        Channel(DIRECT_CAPACITY, BufferOverflow.DROP_OLDEST, onUndeliveredElement = onUndelivered)
    fun continuousTap(): Channel<AudioWindow> = Channel(ContinuousCaptionPcm.TAP_CAPACITY, BufferOverflow.DROP_OLDEST)
    fun continuousService(onUndelivered: (AudioWindow) -> Unit): Channel<AudioWindow> =
        Channel(ContinuousCaptionPcm.SERVICE_CAPACITY, BufferOverflow.DROP_OLDEST, onUndeliveredElement = onUndelivered)
}