package mnstudio.apps.mnstreamx.player.caption

import mnstudio.apps.mnstreamx.domain.caption.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer

/** Only decoded audio from this player is copied. No microphone or system-wide capture. */
class CaptionAudioTap : CaptionAudioInput {
    private class Receiver {
        val queue = Channel<AudioWindow>(1, BufferOverflow.DROP_OLDEST)
        var format: PcmFormat? = null
        var assembler: PcmWindowAssembler? = null
    }
    @Volatile private var active: Receiver? = null
    @Volatile private var windowMillis = 5000
    @Volatile override var positionUs: Long = Long.MIN_VALUE
        private set
    @Volatile override var languageHint: String? = null
        private set
    fun sourceLanguage(tag: String?) {
        val normalized = mnstudio.apps.mnstreamx.domain.model.CaptionLanguage.fromTag(tag)?.tag
        if (languageHint == normalized) return
        languageHint = normalized
        changes.value++
    }
    private val changes = MutableStateFlow(0L)
    val epoch = changes.asStateFlow()
    override fun limitWindow(millis: Int) {
        windowMillis = millis.coerceIn(CaptionWindowRecovery.MIN_CAPTURE_MILLIS, 5000)
    }
    override fun open(): CaptionFeed {
        val receiver = Receiver()
        active?.queue?.close()
        active = receiver
        return CaptionFeed(receiver.queue) {
            if (active === receiver) active = null
            receiver.queue.close()
        }
    }
    fun position(value: Long) { positionUs = value }
    fun discontinuity() {
        positionUs = Long.MIN_VALUE
        active?.assembler?.reset()
        changes.value++
    }
    fun accept(data: ByteBuffer, ptsUs: Long, format: PcmFormat?) {
        val receiver = active ?: return
        if (format == null || !format.supported) return
        if (receiver.format != format) {
            receiver.format = format
            receiver.assembler = PcmWindowAssembler(format) { receiver.queue.trySend(it) }
        }
        receiver.assembler?.let { assembler ->
            assembler.limitWindow(windowMillis)
            assembler.accept(data, ptsUs)
        }
    }
}