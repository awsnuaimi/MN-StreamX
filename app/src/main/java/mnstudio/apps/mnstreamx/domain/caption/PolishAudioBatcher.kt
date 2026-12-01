package mnstudio.apps.mnstreamx.domain.caption

import kotlinx.coroutines.channels.ReceiveChannel
import java.util.ArrayDeque
import kotlin.math.abs

/** Amortize cold model handoffs over queued, contiguous PCM without delaying fresh audio. */
internal class PolishAudioBatcher(private val windows: ReceiveChannel<AudioWindow>) {
    private val pending = ArrayDeque<AudioWindow>()
    private var lastCostMillis = 0L

    fun observeCost(millis: Long) {
        lastCostMillis = millis.coerceIn(0, 60_000)
    }

    suspend fun next(positionUs: () -> Long): AudioWindow? {
        if (pending.isEmpty()) pending.addLast(windows.receiveCatching().getOrNull() ?: return null)
        var dropped = 0
        // Bound both the amount of work here and the references held across calls.
        for (index in 0 until CaptionAudioBuffer.POLISH_CAPACITY) {
            val next = windows.tryReceive().getOrNull() ?: break
            if (pending.size == CaptionAudioBuffer.POLISH_CAPACITY) {
                pending.removeFirst()
                dropped++
            }
            pending.addLast(next)
        }
        val position = positionUs()
        val queueBudget = (CaptionPresentation.MAX_WINDOW_LAG_MS - lastCostMillis - 1000L)
            .coerceIn(0L, 8000L)
        while (pending.isNotEmpty()) {
            val first = pending.removeFirst()
            if (!valid(first)) {
                // Preserve silence markers and invalid-window handling in the pipeline.
                record(1, dropped, first.durationMillis)
                return first
            }
            val group = mutableListOf(first)
            var sampleCount = first.samples.size
            while (pending.isNotEmpty()) {
                val candidate = pending.first
                val previous = group.last()
                val end = previous.startUs + previous.samples.size * 1_000_000L / 16000
                if (!valid(candidate) || sampleCount + candidate.samples.size > MAX_SAMPLES ||
                    abs(candidate.startUs - end) > CONTIGUITY_US || candidate.startUs <= previous.startUs) break
                group.add(pending.removeFirst())
                sampleCount += candidate.samples.size
            }
            val duration = sampleCount * 1000L / 16000
            // Avoid spending another full cold inference cycle on a batch likely to expire
            // before publication. Keep the newest available speech even under overload.
            if (pending.any(::valid) && position != Long.MIN_VALUE &&
                position - (first.startUs + duration * 1000) > queueBudget * 1000) {
                dropped += group.size
                continue
            }
            val result = if (group.size == 1) first else {
                val merged = FloatArray(sampleCount)
                var offset = 0
                for (window in group) {
                    window.samples.copyInto(merged, offset)
                    offset += window.samples.size
                }
                AudioWindow(merged, first.startUs)
            }
            record(group.size, dropped, duration)
            return result
        }
        return null
    }

    private fun valid(window: AudioWindow) = window.samples.size in 16000..MAX_SAMPLES

    private fun record(count: Int, dropped: Int, duration: Long) {
        CaptionDiagnosticJournal.record("CAPTION_BATCH", 0,
            "windows=$count,dropped=$dropped,audio_ms=$duration")
    }

    companion object {
        private const val MAX_SAMPLES = 80_000
        private const val CONTIGUITY_US = 20_000L
    }
}