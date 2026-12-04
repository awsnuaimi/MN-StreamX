package mnstudio.apps.mnstreamx.data.caption.root

import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File

/** Own on one worker only; caller joins that worker before closing native resources. */
internal class RootVoskVoice(folder: File) : RootSpeechRecognizer, AutoCloseable {
    private val model = Model(folder.absolutePath)
    private var voice: Recognizer? = null
    init {
        try { voice = Recognizer(model, 16000f).also { it.setWords(true) } }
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
        return if (recognizer.acceptWaveForm(pcm, pcm.size)) result(recognizer.result) else null
    }
    override fun finish() = result(checkNotNull(voice).finalResult)
    override fun reset() = checkNotNull(voice).reset()
    override fun close() {
        val previous = voice ?: return; voice = null
        try { previous.close() } finally { model.close() }
    }
}