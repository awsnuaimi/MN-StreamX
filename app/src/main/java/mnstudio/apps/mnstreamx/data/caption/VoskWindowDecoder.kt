package mnstudio.apps.mnstreamx.data.caption

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import mnstudio.apps.mnstreamx.domain.caption.CaptionDiagnosticJournal
import mnstudio.apps.mnstreamx.domain.caption.CaptionPcm16
import mnstudio.apps.mnstreamx.domain.caption.AudioWindow
import mnstudio.apps.mnstreamx.domain.caption.DirectGroupPolicy
import mnstudio.apps.mnstreamx.domain.repository.TimedSpeech
import mnstudio.apps.mnstreamx.domain.model.SpeechText

internal interface VoskWindowRecognizer {
    fun reset()
    /** Synchronously consumes samples; must not retain the caller's reusable buffer. */
    fun accept(samples: ShortArray): String?
    fun finish(): String
}

/** Polish windows consume every sample; other Vosk routes retain their decode allowance. */
internal class VoskWindowDecoder(
    private val now: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    /** Keep recognizer context across contiguous windows. Each nonempty native
     * endpoint becomes its own timed output, even inside the same PCM window.
     * Endpoints are not speaker identities. At most six outputs are admitted;
     * excess endpoints are counted rather than merged into another utterance.
     * Times remain approximate PCM-consumption boundaries. */
    suspend fun decodeGroup(windows: List<AudioWindow>, voice: VoskWindowRecognizer,
        beforeWindow: () -> Unit): List<TimedSpeech> {
        require(windows.size in 1..DirectGroupPolicy.MAX_WINDOWS && windows.sumOf { it.samples.size } <= DirectGroupPolicy.MAX_SAMPLES)
        require(windows.all { it.samples.isNotEmpty() })
        val context = currentCoroutineContext()
        val started = now()
        val output = ArrayList<TimedSpeech>()
        // The native API consumes PCM synchronously. Keep the 100ms endpoint
        // cadence, but avoid allocating a new ShortArray on every full chunk.
        val pcm = ShortArray(1600)
        var segmentStart = windows.first().startUs
        var previousEnd = segmentStart
        var slot = -1
        var outputSlot = -2
        var resets = 0
        var separated = 0
        var overflow = 0
        fun emit(text: String, endUs: Long) {
            if (text.isNotBlank()) {
                val end = maxOf(segmentStart, endUs)
                if (outputSlot == slot) {
                    separated++
                }
                outputSlot = slot
                if (output.size < DirectGroupPolicy.MAX_WINDOWS) {
                    output.add(TimedSpeech(text.trim(), segmentStart, end))
                } else overflow++
            }
            segmentStart = endUs
        }
        for (window in windows) {
            context.ensureActive()
            beforeWindow()
            // Never join across dropped audio, a seek or a discontinuity.
            if (slot < 0 || kotlin.math.abs(window.startUs - previousEnd) > 100_000L) {
                if (slot >= 0) {
                    context.ensureActive()
                    emit(voice.finish(), previousEnd)
                }
                voice.reset()
                resets++
                segmentStart = window.startUs
            }
            slot++
            val windowStarted = now()
            var offset = 0
            while (offset < window.samples.size) {
                context.ensureActive()
                val count = minOf(1600, window.samples.size - offset)
                val chunk = if (count == pcm.size) pcm else ShortArray(count)
                CaptionPcm16.fill(window.samples, offset, chunk)
                val part = voice.accept(chunk)
                offset += count
                if (part != null) emit(part, window.startUs + offset * 1_000_000L / 16000)
            }
            previousEnd = window.startUs + window.samples.size * 1_000_000L / 16000
            CaptionDiagnosticJournal.record("VOSK_WINDOW", (now() - windowStarted).coerceAtLeast(0),
                "audio_ms=${window.durationMillis},accepted_ms=${window.durationMillis},partial=false")
        }
        context.ensureActive()
        emit(voice.finish(), previousEnd)
        context.ensureActive()
        CaptionDiagnosticJournal.record("DIRECT_STREAM", (now() - started).coerceAtLeast(0),
            "windows=${windows.size},resets=$resets,segments=${output.size}")
        CaptionDiagnosticJournal.record("DIRECT_BOUNDARIES", 0, "separated=$separated")
        CaptionDiagnosticJournal.record("DIRECT_ENDPOINTS", 0, "ready=${output.size},overflow=$overflow")
        return output
    }

    suspend fun decode(samples: FloatArray, language: String, voice: VoskWindowRecognizer): SpeechText {
        require(samples.size <= 96000)
        val context = currentCoroutineContext()
        context.ensureActive()
        val started = now()
        voice.reset()
        val parts = mutableListOf<String>()
        val pcm = ShortArray(1600)
        var offset = 0
        while (offset < samples.size) {
            context.ensureActive()
            if (language != "pl" && offset > 0 && now() - started >= 8000) break
            val count = minOf(1600, samples.size - offset)
            val chunk = if (count == pcm.size) pcm else ShortArray(count)
            CaptionPcm16.fill(samples, offset, chunk)
            voice.accept(chunk)
                ?.takeIf { it.isNotBlank() }?.let(parts::add)
            offset += count
        }
        context.ensureActive()
        voice.finish().takeIf { it.isNotBlank() }?.let(parts::add)
        context.ensureActive()
        val acceptedMillis = offset * 1000L / 16000
        CaptionDiagnosticJournal.record("VOSK_WINDOW", (now() - started).coerceAtLeast(0),
            "audio_ms=${samples.size * 1000L / 16000},accepted_ms=$acceptedMillis,partial=${offset < samples.size}")
        return SpeechText(language, parts.joinToString(" ").trim().take(2000), 0, acceptedMillis)
    }
}
