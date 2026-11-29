package mnstudio.apps.mnstreamx.domain.caption

import java.io.InputStream

/** Reads only signal and crashed-thread symbols from Android's tombstone protobuf. */
internal object CaptionNativeTombstone {
    const val MAX_BYTES = 512 * 1024
    data class Details(val signal: Int = 0, val frames: List<String> = emptyList(), val allocationFailure: Boolean = false)

    fun read(input: InputStream): Details {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (output.size() < MAX_BYTES) {
            val count = input.read(buffer, 0, minOf(buffer.size, MAX_BYTES - output.size()))
            if (count <= 0) break
            output.write(buffer, 0, count)
        }
        return parse(output.toByteArray())
    }

    fun parse(bytes: ByteArray): Details {
        if (bytes.size > MAX_BYTES) return Details()
        var tid = 0L
        var signal = 0
        var allocation = false
        val threads = mutableListOf<Reader>()
        val root = Reader(bytes, 0, bytes.size)
        while (true) {
            val field = root.next() ?: break
            when (field.number) {
                6 -> tid = field.value
                10 -> {
                    val info = field.message() ?: continue
                    while (true) {
                        val value = info.next() ?: break
                        if (value.number == 1 && value.wire == 0) signal = value.value.toInt()
                    }
                }
                14 -> {
                    val message = field.text().lowercase()
                    allocation = "bad_alloc" in message || "out of memory" in message || "failed to allocate" in message
                }
                16 -> if (threads.size < 128) field.message()?.let(threads::add)
            }
        }
        val frames = mutableListOf<String>()
        for (entry in threads) {
            var key = 0L
            var thread: Reader? = null
            while (true) {
                val field = entry.next() ?: break
                if (field.number == 1 && field.wire == 0) key = field.value
                if (field.number == 2) thread = field.message()
            }
            if (key != tid || tid == 0L) continue
            val values = thread ?: continue
            while (frames.size < 12) {
                val field = values.next() ?: break
                if (field.number != 4) continue
                val frame = field.message() ?: continue
                var function = ""
                var library = ""
                var address = 0L
                while (true) {
                    val part = frame.next() ?: break
                    when (part.number) {
                        1 -> if (part.wire == 0) address = part.value
                        4 -> function = part.text().take(180)
                        6 -> library = part.text().substringAfterLast('/').take(100)
                    }
                }
                // Only ELF symbol names and library basenames leave the protobuf.
                function = function.filter { it.isLetterOrDigit() || it in "_:~<>(), *&.+-[]" }
                library = library.filter { it.isLetterOrDigit() || it in "._!+-" }
                if (library.isNotBlank()) frames += "$library +0x${address.toString(16)} $function".trim()
            }
            break
        }
        return Details(signal, frames, allocation)
    }

    private class Reader(val bytes: ByteArray, var position: Int, val end: Int) {
        fun next(): Field? {
            if (position >= end) return null
            val tag = varint() ?: return null
            val number = (tag ushr 3).toInt()
            val wire = (tag and 7).toInt()
            if (number <= 0) return null
            return when (wire) {
                0 -> varint()?.let { Field(number, wire, it, bytes, position, position) }
                1, 5 -> {
                    val count = if (wire == 1) 8 else 4
                    if (count > end - position) return null
                    position += count
                    Field(number, wire, 0, bytes, position, position)
                }
                2 -> {
                    val length = varint() ?: return null
                    if (length < 0 || length > end - position) return null
                    val start = position
                    position += length.toInt()
                    Field(number, wire, 0, bytes, start, position)
                }
                else -> null
            }
        }

        private fun varint(): Long? {
            var value = 0L
            for (index in 0..9) {
                if (position >= end) return null
                val current = bytes[position++].toInt() and 255
                if (index == 9 && current > 1) return null
                value = value or ((current and 127).toLong() shl (index * 7))
                if (current and 128 == 0) return value
            }
            return null
        }
    }

    private class Field(val number: Int, val wire: Int, val value: Long,
        private val bytes: ByteArray, private val start: Int, private val end: Int) {
        fun message(): Reader? = if (wire == 2) Reader(bytes, start, end) else null
        fun text(): String = if (wire == 2) bytes.decodeToString(start, minOf(end, start + 2048)) else ""
    }
}