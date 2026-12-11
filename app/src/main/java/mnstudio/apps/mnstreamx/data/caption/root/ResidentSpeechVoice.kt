package mnstudio.apps.mnstreamx.data.caption.root

import mnstudio.apps.mnstreamx.domain.caption.AudioWindow
import mnstudio.apps.mnstreamx.domain.caption.ContinuousCaptionScheduler

/** Preserve PCM and media timestamps even when an in-flight renderer window is longer than 2s. */
internal class ResidentSpeechVoice(voice: RootSpeechRecognizer, onClause: (Int) -> Unit = {},
    bounded: Boolean = false, onSegmentation: (RootSpeechStream.Segmentation) -> Unit = {},
    private val memory: () -> Unit) :
    ContinuousCaptionScheduler.Voice {
    private val stream = RootSpeechStream(voice, clauses = true, onClause = onClause,
        bounded = bounded, onSegmentation = onSegmentation)
    private fun send(segment: RootSpeechStream.Segment, deliver: (ContinuousCaptionScheduler.Segment) -> Unit) =
        deliver(ContinuousCaptionScheduler.Segment(segment.text, segment.startUs, segment.endUs))
    override fun accept(window: AudioWindow, check: () -> Unit,
        deliver: (ContinuousCaptionScheduler.Segment) -> Unit) {
        var offset = 0
        while (offset < window.samples.size) {
            val end = minOf(offset + 32000, window.samples.size)
            val chunk = if (offset == 0 && end == window.samples.size) window.samples else
                window.samples.copyOfRange(offset, end)
            stream.accept(AudioWindow(chunk, window.startUs + offset * 1_000_000L / 16000),
                { check(); memory() }) { segment -> send(segment, deliver) }
            offset = end
        }
    }
    override fun finish(deliver: (ContinuousCaptionScheduler.Segment) -> Unit) =
        stream.finish { segment -> send(segment, deliver) }
}
