package mnstudio.apps.mnstreamx.data.caption

import com.google.gson.stream.JsonReader
import java.io.File
import mnstudio.apps.mnstreamx.data.caption.root.CompactCaptionVocabulary

/** The selected bilingual model defines its own IDs and independent source/target tokenizers. */
internal class MarianTokenizer(folder: File, private val config: MarianModelConfig,
    private val prefix: String?, private val compact: CompactCaptionVocabulary? = null) : AutoCloseable {
    private val native = NativePieces()
    private val vocabulary = HashMap<String, Int>(if (compact == null) config.vocabulary * 4 / 3 + 1 else 0)
    private val decoder = arrayOfNulls<String>(if (compact == null) config.vocabulary else 0)
    private var source = 0L
    private var target = 0L
    private val unknown: Int
    init {
        if (compact == null) folder.resolve("vocab.json").reader().buffered().use { reader ->
            JsonReader(reader).use { json ->
                json.beginObject()
                while (json.hasNext()) {
                    val piece = json.nextName(); val id = json.nextInt()
                    require(id in decoder.indices && decoder[id] == null)
                    vocabulary[piece] = id; decoder[id] = piece
                }
                json.endObject()
            }
        }
        require(compact != null || vocabulary.size == config.vocabulary)
        unknown = checkNotNull(id("<unk>"))
        require(checkNotNull(id("</s>")).toLong() == config.eos)
        if (prefix != null) require(id(prefix) != null)
        try {
            source = native.create(folder.resolve("source.spm").absolutePath)
            target = native.create(folder.resolve("target.spm").absolutePath)
            check(source != 0L && target != 0L)
        } catch (error: Throwable) { close(); throw error }
    }
    private fun id(piece: String): Int? = compact?.id(piece) ?: vocabulary[piece]
    fun encode(text: String): LongArray {
        check(source != 0L)
        require(text.length <= 2000) { "Caption text exceeds the bounded input window" }
        val pieces = native.encode(source, text)
        if (compact == null) return MarianTokenIds.encode(pieces, vocabulary, unknown, config.eos, prefix)
        require(pieces.size <= 190)
        val offset = if (prefix == null) 0 else 1
        return LongArray(pieces.size + offset + 1).also { ids ->
            if (prefix != null) ids[0] = checkNotNull(id(prefix)).toLong()
            pieces.forEachIndexed { i, piece -> ids[i + offset] = (id(piece) ?: unknown).toLong() }
            ids[ids.lastIndex] = config.eos
        }
    }
    fun decode(ids: List<Long>): String {
        check(target != 0L)
        val pieces = ids.takeWhile { it != config.eos }.filter { it != config.pad }
            .map { compact?.piece(it.toInt()) ?: requireNotNull(decoder.getOrNull(it.toInt())) }.toTypedArray()
        return native.decode(target, pieces).trim()
    }
    override fun close() {
        if (source != 0L) { native.release(source); source = 0 }
        if (target != 0L) { native.release(target); target = 0 }
    }
}