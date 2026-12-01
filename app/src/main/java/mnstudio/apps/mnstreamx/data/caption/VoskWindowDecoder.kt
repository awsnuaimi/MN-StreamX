package mnstudio.apps.mnstreamx.data.caption

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import mnstudio.apps.mnstreamx.domain.caption.CaptionDiagnosticJournal
import mnstudio.apps.mnstreamx.domain.caption.CaptionPcm16
import mnstudio.apps.mnstreamx.domain.model.SpeechText

internal interface VoskWindowRecognizer {
    fun reset()
    fun accept(samples: ShortArray): String?
    fun finish(): String
}

/** Polish windows consume every sample; other Vosk routes retain their decode allowance. */
internal class VoskWindowDecoder(
    private val now: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    suspend fun decode(samples: FloatArray, language: String, voice: VoskWindowRecognizer): SpeechText {
        require(samples.size <= 96000)
        val context = currentCoroutineContext()
        context.ensureActive()
        val started = now()
        voice.reset()
        val parts = mutableListOf<String>()
        var offset = 0
        while (offset < samples.size) {
            context.ensureActive()
            if (language != "pl" && offset > 0 && now() - started >= 8000) break
            val count = minOf(1600, samples.size - offset)
            voice.accept(CaptionPcm16.shorts(samples, offset, count))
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