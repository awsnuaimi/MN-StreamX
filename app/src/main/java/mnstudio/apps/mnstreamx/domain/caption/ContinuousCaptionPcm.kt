package mnstudio.apps.mnstreamx.domain.caption

/** Same 12s/16s PCM reserves as 6/8 two-second windows, delivered every half second.
 * No sample or media-time change; transport subdivision is independent of ASR endpoints. */
internal object ContinuousCaptionPcm {
    const val WINDOW_MS = 500
    const val SAMPLES = WINDOW_MS * 16
    const val TAP_CAPACITY = 24
    const val SERVICE_CAPACITY = 32

    fun receive(pcm: ShortArray, startUs: Long, offer: (AudioWindow) -> Unit) {
        if (pcm.isEmpty()) { offer(AudioWindow(FloatArray(0), startUs)); return }
        var offset = 0
        while (offset < pcm.size) {
            val count = minOf(SAMPLES, pcm.size - offset)
            val samples = FloatArray(count) { pcm[offset + it] / 32768f }
            offer(AudioWindow(samples, startUs + offset * 1_000_000L / 16000))
            offset += count
        }
    }
}