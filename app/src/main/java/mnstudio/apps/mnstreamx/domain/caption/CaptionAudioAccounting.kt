package mnstudio.apps.mnstreamx.domain.caption

/** Per-service-session counters, including cancellation in undelivered totals.
 * Use exact sample counts internally, then convert to milliseconds. */
internal class CaptionAudioAccounting {
    data class Snapshot(val received: Long, val receivedMs: Long, val dropped: Long, val droppedMs: Long)
    data class Discard(val activeMs: Long, val closingMs: Long, val sendFailMs: Long)
    private var closing = false
    private var activeSamples = 0L
    private var closingSamples = 0L
    private var sendFailSamples = 0L
    private var received = 0L
    private var receivedSamples = 0L
    private var dropped = 0L
    private var droppedSamples = 0L
    @Synchronized fun receive(window: AudioWindow) { received++; receivedSamples += window.samples.size }
    @Synchronized fun beginClosing() { closing = true }
    @Synchronized fun undelivered(window: AudioWindow) {
        dropped++; droppedSamples += window.samples.size
        if (closing) closingSamples += window.samples.size else activeSamples += window.samples.size
    }
    @Synchronized fun sendFailed(window: AudioWindow) {
        dropped++; droppedSamples += window.samples.size; sendFailSamples += window.samples.size
    }
    @Synchronized fun discardSnapshot() = Discard(activeSamples / 16, closingSamples / 16, sendFailSamples / 16)
    @Synchronized fun snapshot() = Snapshot(received, receivedSamples / 16, dropped, droppedSamples / 16)
}