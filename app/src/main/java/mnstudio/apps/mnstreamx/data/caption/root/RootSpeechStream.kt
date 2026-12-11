package mnstudio.apps.mnstreamx.data.caption.root

import mnstudio.apps.mnstreamx.domain.caption.AudioWindow
import mnstudio.apps.mnstreamx.domain.caption.CaptionPcm16
import kotlin.math.abs

internal interface RootSpeechRecognizer {
    data class Endpoint(val text: String, val startSeconds: Double? = null, val endSeconds: Double? = null)
    fun accept(pcm: ShortArray): Endpoint?
    fun finish(): Endpoint
    fun reset()
    /** Finalize at a confirmed acoustic pause, or decline if word evidence is insufficient. */
    fun boundary(): Endpoint? = null
    /** Finalize the running decoder without closing its model or replaying PCM. */
    fun forceBoundary(): Endpoint = error("forced-boundary-not-supported")
}

/** Opt-in bounded segmentation. Natural endpoints take priority, then corroborated acoustic
 * pauses, then a mandatory native final result at six seconds of PCM or media time.
 * Never publish partial hypotheses. The legacy laboratory/control path stays unchanged. */
internal class RootSpeechStream(private val voice: RootSpeechRecognizer, clauses: Boolean = false,
    private val onClause: (Int) -> Unit = {}, private val bounded: Boolean = false,
    private val onSegmentation: (Segmentation) -> Unit = {}) {
    data class Segment(val text: String, val startUs: Long, val endUs: Long)
    data class Segmentation(val natural: Long = 0, val acoustic: Long = 0, val forced: Long = 0,
        val forcedEmpty: Long = 0, val maxUtteranceMs: Long = 0, val timestampRepairs: Long = 0)
    private enum class Kind { NATURAL, ACOUSTIC, FORCED, FINISH }
    private var previousEnd: Long? = null
    private var epoch = 0L
    private var sentenceStart = 0L
    private var sentenceSamples = 0L
    private val pcm = ShortArray(1600)
    private var finished = false
    private val boundary = if (clauses) RootSpeechBoundary() else null
    private var clauseCount = 0
    private var stats = Segmentation()
    var resets = 0; private set
    var audioSamples = 0L; private set
    var gapsUs = 0L; private set

    private fun emit(endpoint: RootSpeechRecognizer.Endpoint, end: Long, kind: Kind, delivered: (Segment) -> Unit) {
        val text = endpoint.text.trim()
        var segment: Segment? = null
        var repaired = false
        if (text.isNotEmpty()) {
            require(text.length <= 2000) { "utterance-too-long" }
            fun time(seconds: Double?, fallback: Long): Long {
                if (seconds == null) return fallback
                require(seconds.isFinite() && seconds >= 0 && seconds <= 86400)
                return (epoch + (seconds * 1_000_000).toLong()).coerceIn(epoch, end)
            }
            if (bounded) {
                // A native Result transition can leave word times slightly outside the current
                // decoder interval. Use the actual consumed PCM interval if metadata is invalid;
                // never reuse an earlier segment's time span or extend beyond consumed audio.
                val floor = sentenceStart.coerceAtMost(end)
                fun nativeTime(seconds: Double?): Long? = seconds?.takeIf {
                    it.isFinite() && it >= 0 && it <= 86400
                }?.let { epoch + (it * 1_000_000).toLong() }
                val rawStart = nativeTime(endpoint.startSeconds)
                val rawEnd = nativeTime(endpoint.endSeconds)
                val invalid = (endpoint.startSeconds != null && rawStart == null) ||
                    (endpoint.endSeconds != null && rawEnd == null) ||
                    (rawStart != null && rawStart >= end) || (rawEnd != null && rawEnd <= floor) ||
                    (rawStart != null && rawEnd != null && rawEnd <= rawStart)
                val start = if (invalid) floor else (rawStart ?: floor).coerceIn(floor, end)
                val stop = if (invalid) end else (rawEnd ?: end).coerceIn(start, end)
                repaired = invalid || (rawStart != null && rawStart != start) || (rawEnd != null && rawEnd != stop)
                segment = Segment(text, start, stop)
            } else {
                val start = time(endpoint.startSeconds, sentenceStart)
                segment = Segment(text, start, time(endpoint.endSeconds, end).coerceAtLeast(start))
            }
        }
        sentenceStart = end
        sentenceSamples = 0
        boundary?.reset()
        if (bounded) {
            stats = stats.copy(natural = stats.natural + if (kind == Kind.NATURAL) 1 else 0,
                acoustic = stats.acoustic + if (kind == Kind.ACOUSTIC) 1 else 0,
                forced = stats.forced + if (kind == Kind.FORCED) 1 else 0,
                forcedEmpty = stats.forcedEmpty + if (kind == Kind.FORCED && segment == null) 1 else 0,
                maxUtteranceMs = maxOf(stats.maxUtteranceMs, segment?.let { (it.endUs - it.startUs) / 1000 } ?: 0),
                timestampRepairs = stats.timestampRepairs + if (repaired) 1 else 0)
            // Record even if downstream admission rejects this final result.
            onSegmentation(stats)
        }
        segment?.let(delivered)
    }

    fun accept(window: AudioWindow, beforeChunk: () -> Unit = {}, delivered: (Segment) -> Unit) {
        check(!finished)
        require(window.startUs >= 0 && window.samples.size in 1..32000)
        val previous = previousEnd
        if (previous == null || abs(window.startUs - previous) > 100_000) {
            if (previous != null) {
                beforeChunk()
                gapsUs += abs(window.startUs - previous)
                // Discard incomplete speech spanning missing PCM, not a fabricated final sentence.
                voice.reset(); resets++
            }
            epoch = window.startUs; sentenceStart = window.startUs; sentenceSamples = 0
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
            offset += count; audioSamples += count; sentenceSamples += count
            val end = window.startUs + offset * 1_000_000L / 16000
            if (endpoint != null) {
                emit(endpoint, end, Kind.NATURAL, delivered)
                continue
            }
            if (clause) {
                beforeChunk()
                val acoustic = voice.boundary()
                if (acoustic != null) {
                    clauseCount++; emit(acoustic, end, Kind.ACOUSTIC, delivered); onClause(clauseCount)
                    continue
                }
            }
            if (bounded && (sentenceSamples >= FORCE_SAMPLES || end - sentenceStart >= FORCE_US)) {
                beforeChunk()
                // Result(), not FinalResult() or Reset(): the next AcceptWaveform continues
                // from the native endpoint transition on the same loaded model.
                val forced = voice.forceBoundary()
                beforeChunk()
                emit(forced, end, Kind.FORCED, delivered)
            }
        }
        previousEnd = window.startUs + window.samples.size * 1_000_000L / 16000
    }
    fun finish(delivered: (Segment) -> Unit) {
        if (finished) return
        finished = true
        // Avoid requesting a second result immediately after a forced/natural endpoint.
        if (bounded && sentenceSamples == 0L) return
        previousEnd?.let { emit(voice.finish(), it, Kind.FINISH, delivered) }
    }
    companion object {
        const val FORCE_SAMPLES = 96_000L
        const val FORCE_US = 6_000_000L
    }
}
