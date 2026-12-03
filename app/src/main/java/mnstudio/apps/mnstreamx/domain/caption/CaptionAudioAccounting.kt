package mnstudio.apps.mnstreamx.domain.caption

/** Per-service-session counters, including cancellation in undelivered totals.
 * Use exact sample counts internally, then convert to milliseconds. */
internal class CaptionAudioAccounting {
    data class Snapshot(val received: Long, val receivedMs: Long, val dropped: Long, val droppedMs: Long)
    private var received = 0L
    private var receivedSamples = 0L
    private var dropped = 0L
    private var droppedSamples = 0L
    @Synchronized fun receive(window: AudioWindow) { received++; receivedSamples += window.samples.size }
    @Synchronized fun undelivered(window: AudioWindow) { dropped++; droppedSamples += window.samples.size }
    @Synchronized fun snapshot() = Snapshot(received, receivedSamples / 16, dropped, droppedSamples / 16)
}