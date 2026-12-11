package mnstudio.apps.mnstreamx.data.caption.root

import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File

/** Own on one worker only; caller joins that worker before closing native resources. */
internal class RootVoskVoice(folder: File) : RootSpeechRecognizer, AutoCloseable {
    private val model = Model(folder.absolutePath)
    private var voice: Recognizer? = null
    private var audioSamples = 0L
    init {
        try { voice = Recognizer(model, 16000f).also { it.setWords(true); it.setPartialWords(true) } }
        catch (e: Throwable) { model.close(); throw e }
    }
    private fun result(raw: String): RootSpeechRecognizer.Endpoint {
        val json = JSONObject(raw); val words = json.optJSONArray("result")
        return RootSpeechRecognizer.Endpoint(json.optString("text"),
            if (words != null && words.length() > 0) words.getJSONObject(0).optDouble("start") else null,
            if (words != null && words.length() > 0) words.getJSONObject(words.length() - 1).optDouble("end") else null)
    }
    override fun accept(pcm: ShortArray): RootSpeechRecognizer.Endpoint? {
        val recognizer = checkNotNull(voice)
        audioSamples += pcm.size
        return if (recognizer.acceptWaveForm(pcm, pcm.size)) result(recognizer.result) else null
    }
    override fun finish() = result(checkNotNull(voice).finalResult)
    // Vosk Result() finalizes the running decoder; its next AcceptWaveform continues via
    // the same endpoint transition used after a naturally detected pause. Do not Reset() here.
    override fun boundary(): RootSpeechRecognizer.Endpoint? {
        val recognizer = checkNotNull(voice)
        val words = JSONObject(recognizer.partialResult).optJSONArray("partial_result") ?: return null
        if (words.length() == 0) return null
        val last = words.optJSONObject(words.length() - 1) ?: return null
        if (!RootSpeechBoundary.wordReady(audioSamples, last.optDouble("end", Double.NaN),
                last.optDouble("conf", Double.NaN))) return null
        // Partial word metadata only confirms the pause. Only the final Result() text is emitted.
        return result(recognizer.result)
    }
    // Hard time boundary, independent of silence or partial confidence. The final native
    // hypothesis may be empty; the stream records this explicitly and never fabricates text.
    override fun forceBoundary() = result(checkNotNull(voice).result)
    override fun reset() { checkNotNull(voice).reset(); audioSamples = 0 }
    override fun close() {
        val previous = voice ?: return; voice = null
        try { previous.close() } finally { model.close() }
    }
}
