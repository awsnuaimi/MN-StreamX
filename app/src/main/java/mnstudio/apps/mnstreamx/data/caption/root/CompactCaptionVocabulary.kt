package mnstudio.apps.mnstreamx.data.caption.root

import com.google.gson.stream.JsonReader
import mnstudio.apps.mnstreamx.data.caption.MarianVocabulary
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/** Exact global Marian IDs; no target-SP ID substitution and no Java vocabulary HashMap. */
internal class CompactCaptionVocabulary(file: File, expectedSize: Int) : AutoCloseable, MarianVocabulary {
    private var bytes: ByteBuffer?
    private val size: Int
    private val slots: Int
    private val payload: Int
    init {
        require(file.length() in 32..16_000_000)
        bytes = RandomAccessFile(file, "r").use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length()).order(ByteOrder.LITTLE_ENDIAN) }
        val b = checkNotNull(bytes)
        require(b.getInt(0) == MAGIC && b.getInt(4) == 1)
        size = b.getInt(8); slots = b.getInt(12); payload = b.getInt(16)
        require(size == expectedSize && size in 1..100000 && slots >= size * 2 && slots <= 524288 && slots and (slots - 1) == 0)
        require(payload == 32 + size * 8 + slots * 4 && b.getInt(20) == b.capacity())
        for (i in 0 until size) {
            val at = b.getInt(32 + i * 8); val length = b.getInt(36 + i * 8)
            require(at >= payload && length in 1..4096 && at <= b.capacity() - length)
        }
        val seen = BooleanArray(size)
        for (i in 0 until slots) {
            val id = b.getInt(32 + size * 8 + i * 4) - 1
            require(id in -1 until size)
            if (id >= 0) { require(!seen[id]); seen[id] = true }
        }
        require(seen.all { it })
    }
    override fun id(piece: String): Int? {
        val b = checkNotNull(bytes) { "vocabulary-closed" }; val encoded = piece.toByteArray(Charsets.UTF_8)
        var slot = hash(encoded) and (slots - 1)
        repeat(slots) {
            val id = b.getInt(32 + size * 8 + slot * 4) - 1
            if (id < 0) return null
            val at = b.getInt(32 + id * 8); val length = b.getInt(36 + id * 8)
            if (length == encoded.size && encoded.indices.all { b.get(at + it) == encoded[it] }) return id
            slot = (slot + 1) and (slots - 1)
        }
        error("invalid-vocabulary-table")
    }
    override fun piece(id: Int): String {
        require(id in 0 until size); val b = checkNotNull(bytes) { "vocabulary-closed" }
        val data = ByteArray(b.getInt(36 + id * 8))
        // Keep the duplicate typed as ByteBuffer: Android's position() returns Buffer.
        val view = b.duplicate()
        view.position(b.getInt(32 + id * 8))
        view.get(data)
        return data.toString(Charsets.UTF_8)
    }
    override fun close() { bytes = null } // Read-only mapping is reclaimed by the VM after the final view dies.
    companion object {
        private const val MAGIC = 0x31564e4d
        private fun hash(bytes: ByteArray): Int {
            var h = 0x811c9dc5.toInt()
            for (b in bytes) h = (h xor (b.toInt() and 255)) * 16777619
            return h
        }
        fun build(source: File, target: File, size: Int) {
            require(size in 1..100000 && !target.exists())
            var slots = 1; while (slots < size * 2) slots *= 2
            val payload = 32 + size * 8 + slots * 4
            val offsets = IntArray(size) { -1 }; val lengths = IntArray(size); val table = IntArray(slots)
            try {
                RandomAccessFile(target, "rw").use { output ->
                    output.setLength(payload.toLong()); output.seek(payload.toLong())
                    source.reader(Charsets.UTF_8).use { text -> JsonReader(text).use { json ->
                        json.beginObject(); var count = 0
                        while (json.hasNext()) {
                            check(!Thread.currentThread().isInterrupted) { "cancelled" }
                            val encoded = json.nextName().toByteArray(Charsets.UTF_8); val id = json.nextInt()
                            require(id in 0 until size && offsets[id] == -1 && encoded.size in 1..4096 && ++count <= size)
                            var slot = hash(encoded) and (slots - 1)
                            while (table[slot] != 0) {
                                val previous = table[slot] - 1
                                if (lengths[previous] == encoded.size) {
                                    val saved = output.filePointer; val old = ByteArray(encoded.size)
                                    output.seek(offsets[previous].toLong()); output.readFully(old); output.seek(saved)
                                    require(!old.contentEquals(encoded)) { "duplicate-piece" }
                                }
                                slot = (slot + 1) and (slots - 1)
                            }
                            require(output.filePointer + encoded.size <= 16_000_000)
                            offsets[id] = output.filePointer.toInt(); lengths[id] = encoded.size; table[slot] = id + 1
                            output.write(encoded)
                        }
                        json.endObject(); require(count == size && json.peek() == com.google.gson.stream.JsonToken.END_DOCUMENT)
                    } }
                    val header = ByteBuffer.allocate(payload).order(ByteOrder.LITTLE_ENDIAN)
                    header.putInt(MAGIC).putInt(1).putInt(size).putInt(slots).putInt(payload).putInt(output.length().toInt()).putLong(0)
                    for (i in 0 until size) header.putInt(offsets[i]).putInt(lengths[i])
                    for (id in table) header.putInt(id)
                    output.seek(0); output.write(header.array()); output.fd.sync()
                }
                CompactCaptionVocabulary(target, size).use { vocabulary ->
                    require(vocabulary.id("<unk>") != null && vocabulary.id("</s>") != null)
                }
            } catch (e: Throwable) { target.delete(); throw e }
        }
    }
}
