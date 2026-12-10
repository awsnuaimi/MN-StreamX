package mnstudio.apps.mnstreamx.data.caption

/** Exact bidirectional global Marian IDs; implementations contain no native inference owners. */
internal interface MarianVocabulary {
    fun id(piece: String): Int?
    fun piece(id: Int): String
}

/** Bounded session-local UTF-8 table. Retains no per-piece String/HashMap or disk mapping. */
internal class PackedMarianVocabulary private constructor(
    private val payload: ByteArray, private val offsets: IntArray,
    private val lengths: IntArray, private val slots: IntArray
) : MarianVocabulary {
    override fun id(piece: String): Int? {
        val encoded = piece.toByteArray(Charsets.UTF_8)
        // Java strings containing unpaired surrogates must not alias a valid piece.
        if (piece.any { it.isSurrogate() } && encoded.toString(Charsets.UTF_8) != piece) return null
        var slot = hash(encoded) and (slots.size - 1)
        repeat(slots.size) {
            val id = slots[slot] - 1
            if (id < 0) return null
            if (matches(payload, offsets[id], lengths[id], encoded)) return id
            slot = (slot + 1) and (slots.size - 1)
        }
        error("invalid-vocabulary-table")
    }

    override fun piece(id: Int): String {
        require(id in offsets.indices)
        return String(payload, offsets[id], lengths[id], Charsets.UTF_8)
    }

    // Array payload only, not a claim about process RSS or total Java heap.
    val arrayBytes: Long get() = payload.size.toLong() + 4L * (offsets.size + lengths.size + slots.size)

    companion object {
        private fun hash(bytes: ByteArray): Int {
            var h = 0x811c9dc5.toInt()
            for (b in bytes) h = (h xor (b.toInt() and 255)) * 16777619
            return h
        }
        private fun matches(payload: ByteArray, at: Int, length: Int, encoded: ByteArray): Boolean =
            length == encoded.size && encoded.indices.all { payload[at + it] == encoded[it] }

        /** Source byte length bounds decoded UTF-8 payload for a valid JSON vocabulary.
         * Parse once; only publish a complete table with unique pieces and IDs. */
        fun build(size: Int, byteLimit: Int, read: ((String, Int) -> Unit) -> Unit): PackedMarianVocabulary {
            require(size in 1..100000 && byteLimit in 1..8 * 1024 * 1024)
            var slotCount = 1
            while (slotCount < size * 2) slotCount *= 2
            val payload = ByteArray(byteLimit)
            val offsets = IntArray(size) { -1 }; val lengths = IntArray(size); val slots = IntArray(slotCount)
            var used = 0; var count = 0
            read { piece, id ->
                require(id in offsets.indices && offsets[id] == -1)
                val encoded = piece.toByteArray(Charsets.UTF_8)
                require(encoded.size in 1..4096 && encoded.toString(Charsets.UTF_8) == piece)
                require(encoded.size <= payload.size - used)
                var slot = hash(encoded) and (slots.size - 1)
                while (slots[slot] != 0) {
                    val previous = slots[slot] - 1
                    require(!matches(payload, offsets[previous], lengths[previous], encoded)) { "duplicate-piece" }
                    slot = (slot + 1) and (slots.size - 1)
                }
                encoded.copyInto(payload, used)
                offsets[id] = used; lengths[id] = encoded.size; slots[slot] = id + 1
                used += encoded.size; count++
            }
            require(count == size)
            return PackedMarianVocabulary(payload, offsets, lengths, slots)
        }
    }
}
