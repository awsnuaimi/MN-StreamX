package mnstudio.apps.mnstreamx.player.caption

import mnstudio.apps.mnstreamx.domain.caption.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer

/** Only decoded audio from this player is copied. No microphone or system-wide capture. */
class CaptionAudioTap : CaptionAudioInput {
    private class Receiver(buffered: Boolean, val continuous: Boolean) {
        val queue = when {
            continuous -> CaptionAudioBuffer.continuousTap()
            buffered -> CaptionAudioBuffer.polish()
            else -> CaptionAudioBuffer.latest()
        }
        var format: PcmFormat? = null
        var assembler: PcmWindowAssembler? = null
        var delivered = false
    }
    /** Temporary counts only. No PCM queue, replay, copies, or work on the renderer beyond
     * counting complete frames while a user-initiated live validation is waiting. */
    private class AudioProgress {
        private var format: PcmFormat? = null
        private var frames = 0L
        private var lastFrames = 0L
        private var advancingMs = 0L

        fun reset() {
            format = null
            frames = 0L
            lastFrames = 0L
            advancingMs = 0L
        }

        fun add(bytes: Int, next: PcmFormat?) {
            if (next == null || !next.supported) { reset(); return }
            if (next != format) { reset(); format = next }
            frames += bytes / (next.channels * next.bytes)
        }

        fun checkProgress(): Boolean {
            val current = format ?: return false
            if (frames == lastFrames) { reset(); return false }
            lastFrames = frames
            advancingMs += POLL_MS
            return advancingMs >= STABLE_MS && frames * 1000 >= current.rate * STABLE_MS
        }
    }

    private var validation: AudioProgress? = null

    /** Require five advancing intervals on the very same tap, even if the sink delivers a burst. */
    internal suspend fun awaitValidationAudio(): Boolean {
        val probe = AudioProgress()
        synchronized(this) {
            if (validation != null) return false
            validation = probe
        }
        try {
            return withTimeoutOrNull(ContinuousCaptionScheduler.AUDIO_WAIT_MS) {
                do { delay(POLL_MS) } while (!synchronized(this@CaptionAudioTap) { probe.checkProgress() })
                true
            } == true
        } finally {
            synchronized(this) { if (validation === probe) validation = null }
        }
    }

    private companion object {
        const val POLL_MS = 1000L
        const val STABLE_MS = 5000L
    }

    @Volatile private var active: Receiver? = null
    @Volatile private var windowMillis = 5000
    @Volatile override var positionUs: Long = Long.MIN_VALUE
        private set
    @Volatile override var languageHint: String? = null
        private set
    @Synchronized fun sourceLanguage(tag: String?) {
        val normalized = mnstudio.apps.mnstreamx.domain.model.CaptionLanguage.fromTag(tag)?.tag
        if (languageHint == normalized) return
        languageHint = normalized
        languageChanges.value++
    }
    private val changes = MutableStateFlow(0L)
    val epoch = changes.asStateFlow()
    private val languageChanges = MutableStateFlow(0L)
    /** Track metadata is independent of PCM continuity. Fixed-language speech must not restart on it. */
    val languageEpoch = languageChanges.asStateFlow()
    override fun limitWindow(millis: Int) {
        windowMillis = millis.coerceIn(CaptionWindowRecovery.MIN_CAPTURE_MILLIS, 5000)
    }
    override fun open(): CaptionFeed = open(false)

    override fun openBuffered(): CaptionFeed = open(true)
    override fun openContinuous(): CaptionFeed = open(true, continuous = true)

    @Synchronized private fun open(buffered: Boolean, continuous: Boolean = false): CaptionFeed {
        val receiver = Receiver(buffered, continuous)
        active?.queue?.cancel()
        active = receiver
        return CaptionFeed(receiver.queue) {
            synchronized(this@CaptionAudioTap) {
                if (active === receiver) active = null
                receiver.queue.cancel()
            }
        }
    }
    fun position(value: Long) { positionUs = value }
    @Synchronized fun discontinuity() {
        validation?.reset()
        positionUs = Long.MIN_VALUE
        active?.let { receiver ->
            receiver.assembler?.reset()
            while (receiver.queue.tryReceive().isSuccess) { /* Drop audio from the old timeline. */ }
            // Initial sink configure/flush/reset can precede both the feed and its first window.
            // No inference state exists for that empty timeline, so it is not a new binding.
            if (receiver.delivered) { receiver.delivered = false; changes.value++ }
        }
    }
    @Synchronized fun accept(data: ByteBuffer, ptsUs: Long, format: PcmFormat?) {
        validation?.add(data.remaining(), format)
        val receiver = active ?: return
        if (format == null || !format.supported) return
        if (receiver.format != format) {
            receiver.format = format
            receiver.assembler = PcmWindowAssembler(format, receiver.continuous) { window ->
                if (receiver.queue.trySend(window).isSuccess) receiver.delivered = true
            }
        }
        receiver.assembler?.let { assembler ->
            assembler.limitWindow(if (receiver.continuous) ContinuousCaptionPcm.WINDOW_MS else windowMillis)
            assembler.accept(data, ptsUs)
        }
    }
}
