package mnstudio.apps.mnstreamx.data.caption.root

import mnstudio.apps.mnstreamx.domain.caption.AudioWindow
import mnstudio.apps.mnstreamx.domain.caption.CaptionPcm16
import kotlin.math.abs

internal interface RootSpeechRecognizer {
    data class Endpoint(val text: String, val startSeconds: Double? = null, val endSeconds: Double? = null)
    fun accept(pcm: ShortArray): Endpoint?
    fun finish(): Endpoint
    fun reset()
    /** Finalize the current decoder result at an externally confirmed acoustic pause. */
    fun boundary(): Endpoint? = null
}

/** Continuous 16kHz stream. Packet boundaries never finalize or reset a sentence.
 * The resident route may request a native final result at a confirmed acoustic clause pause. */
internal class RootSpeechStream(private val voice: RootSpeechRecognizer, clauses: Boolean = false,
    private val onClause: (Int) -> Unit = {}) {
    data class Segment(val text: String, val startUs: Long, val endUs: Long)
    private var previousEnd: Long? = null
    private var epoch = 0L
    private var sentenceStart = 0L
    private val pcm = ShortArray(1600)
    private var finished = false
    private val boundary = if (clauses) RootSpeechBoundary() else null
    private var clauseCount = 0
    var resets = 0; private set
    var audioSamples = 0L; private set
    var gapsUs = 0L; private set
    private fun emit(endpoint: RootSpeechRecognizer.Endpoint, end: Long, delivered: (Segment) -> Unit) {
        val text = endpoint.text.trim()
        if (text.isNotEmpty()) {
            require(text.length <= 2000) { "utterance-too-long" }
            fun time(seconds: Double?, fallback: Long): Long = if (seconds == null) fallback else {
                require(seconds.isFinite() && seconds >= 0 && seconds <= 86400)
                (epoch + (seconds * 1_000_000).toLong()).coerceIn(epoch, end)
            }
            val start = time(endpoint.startSeconds, sentenceStart)
            val stop = time(endpoint.endSeconds, end).coerceAtLeast(start)
            delivered(Segment(text, start, stop))
        }
        sentenceStart = end
    }
    fun accept(window: AudioWindow, beforeChunk: () -> Unit = {}, delivered: (Segment) -> Unit) {
        check(!finished)
        require(window.startUs >= 0 && window.samples.size in 1..32000)
        val previous = previousEnd
        if (previous == null || abs(window.startUs - previous) > 100_000) {
            if (previous != null) {
                gapsUs += abs(window.startUs - previous)
                // Incomplete speech spanning missing PCM must not become a fabricated complete sentence.
                voice.reset(); resets++
            }
            epoch = window.startUs; sentenceStart = window.startUs
            boundary?.reset()
        }
        var offset = 0
        while (offset < window.samples.size) {
            beforeChunk()
            val count = minOf(pcm.size, window.samples.size - offset)
            val chunk = if (count == pcm.size) pcm else ShortArray(count)
            CaptionPcm16.fill(window.samples, offset, chunk)
            val clause = boundary?.accept(chunk) == true
            val endpoint = voice.accept(chunk)
            offset += count; audioSamples += count
            val end = window.startUs + offset * 1_000_000L / 16000
            if (endpoint != null) {
                emit(endpoint, end, delivered); boundary?.reset()
            } else if (clause) {
                beforeChunk()
                voice.boundary()?.let {
                    // This is the decoder's final result, never a partial hypothesis or guessed text.
                    clauseCount++; emit(it, end, delivered); boundary?.reset(); onClause(clauseCount)
                }
            }
        }
        previousEnd = window.startUs + window.samples.size * 1_000_000L / 16000
    }
    fun finish(delivered: (Segment) -> Unit) {
        if (finished) return
        finished = true
        previousEnd?.let { emit(voice.finish(), it, delivered) }
    }
}