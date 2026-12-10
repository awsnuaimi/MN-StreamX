package mnstudio.apps.mnstreamx.data.caption.direct

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import mnstudio.apps.mnstreamx.data.caption.MarianModelConfig
import mnstudio.apps.mnstreamx.data.caption.PackedMarianVocabulary
import java.io.File

/** Called only after pinned bundle verification under the existing model-tree lock. */
internal object DirectVocabularyReader {
    fun read(folder: File, check: () -> Unit): PackedMarianVocabulary {
        check()
        val config = MarianModelConfig.read(folder)
        val source = folder.resolve("vocab.json")
        val length = source.length()
        require(length in 1..8 * DirectLabPolicy.MIB)
        val vocabulary = PackedMarianVocabulary.build(config.vocabulary, length.toInt()) { accept ->
            source.reader(Charsets.UTF_8).buffered().use { reader ->
                JsonReader(reader).use { json ->
                    json.beginObject(); var count = 0
                    while (json.hasNext()) {
                        if (count++ % 256 == 0) check()
                        accept(json.nextName(), json.nextInt())
                    }
                    json.endObject(); require(json.peek() == JsonToken.END_DOCUMENT)
                }
            }
        }
        require(vocabulary.id("<unk>") != null && vocabulary.id("</s>")?.toLong() == config.eos)
        require(vocabulary.id(DirectLabPolicy.PREFIX) != null)
        check()
        return vocabulary
    }
}
