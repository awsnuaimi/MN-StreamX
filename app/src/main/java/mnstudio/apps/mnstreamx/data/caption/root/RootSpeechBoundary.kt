package mnstudio.apps.mnstreamx.data.caption.root

/** Clause candidate, not speaker recognition. Inspect 10ms PCM frames and require an actual
 * 200ms quiet tail after at least 3s of audio and 500ms above the quiet floor. Never cut on time alone. */
internal class RootSpeechBoundary {
    private var total = 0L
    private var audible = 0L
    private var quiet = 0L
    private var frameCount = 0
    private var energy = 0L

    fun reset() { total = 0; audible = 0; quiet = 0; frameCount = 0; energy = 0 }
    fun accept(pcm: ShortArray): Boolean {
        for (sample in pcm) {
            val value = sample.toLong()
            energy += value * value; frameCount++; total++
            if (frameCount == 160) {
                if (energy <= 68719L * frameCount) quiet += frameCount
                else { quiet = 0; audible += frameCount }
                energy = 0; frameCount = 0
            }
        }
        return total >= 48000 && audible >= 8000 && quiet >= 3200
    }
    companion object {
        /** Corroborate the energy pause with a recent complete word, never an old/uncertain hypothesis. */
        fun wordReady(audioSamples: Long, endSeconds: Double, confidence: Double): Boolean {
            if (audioSamples < 0 || !endSeconds.isFinite() || endSeconds < 0 ||
                !confidence.isFinite() || confidence !in 0.8..1.0) return false
            val age = audioSamples / 16000.0 - endSeconds
            return age in 0.15..0.6
        }
    }
}