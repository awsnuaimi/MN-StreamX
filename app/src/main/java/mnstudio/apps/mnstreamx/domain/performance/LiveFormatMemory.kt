package mnstudio.apps.mnstreamx.domain.performance

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream

internal data class LiveFormatPreference(val format: LiveStreamFormatHint, val at: Long)

/** 128 account/channel-scoped preferences; only opaque SHA-256 keys and enums on disk. */
internal object LiveFormatMemoryCodec {
    const val LIMIT = 128
    const val MAX_BYTES = 16 * 1024L
    const val TTL_MS = 24 * 60 * 60 * 1_000L
    private const val MAGIC = 0x4d4e4635
    private val keyPattern = Regex("[0-9a-f]{64}")
    fun validKey(key: String) = keyPattern.matches(key)
    fun fresh(value: LiveFormatPreference, now: Long) = value.at > 0 && now >= value.at &&
        now - value.at <= TTL_MS && value.format.isSwitchable()
    fun read(input: InputStream): Map<String, LiveFormatPreference> {
        val data = DataInputStream(input)
        require(data.readInt() == MAGIC)
        val count = data.readInt(); require(count in 0..LIMIT)
        val result = LinkedHashMap<String, LiveFormatPreference>()
        repeat(count) {
            val key = data.readUTF(); require(validKey(key) && key !in result)
            val format = when (data.readUnsignedByte()) { 1 -> LiveStreamFormatHint.TS; 2 -> LiveStreamFormatHint.HLS; else -> error("Invalid format") }
            val at = data.readLong(); require(at > 0)
            result[key] = LiveFormatPreference(format, at)
        }
        require(data.read() == -1)
        return result
    }
    fun write(output: OutputStream, values: Map<String, LiveFormatPreference>) {
        require(values.size <= LIMIT)
        val data = DataOutputStream(output)
        data.writeInt(MAGIC); data.writeInt(values.size)
        for ((key, value) in values) {
            require(validKey(key) && value.format.isSwitchable() && value.at > 0)
            data.writeUTF(key); data.writeByte(if (value.format == LiveStreamFormatHint.TS) 1 else 2); data.writeLong(value.at)
        }
        data.flush()
    }
}

/** A short process-local cooldown also applies across re-selections and caption mode changes. */
internal class LiveFormatCooldown {
    private val last = LinkedHashMap<String, Long>()
    @Synchronized fun claim(key: String, now: Long): Boolean {
        if (!LiveFormatMemoryCodec.validKey(key)) return false
        if (last[key]?.let { now - it in 0 until COOLDOWN_MS } == true) return false
        last.remove(key); last[key] = now
        while (last.size > LiveFormatMemoryCodec.LIMIT) last.remove(last.keys.first())
        return true
    }
    companion object { const val COOLDOWN_MS = 10 * 60 * 1_000L }
}