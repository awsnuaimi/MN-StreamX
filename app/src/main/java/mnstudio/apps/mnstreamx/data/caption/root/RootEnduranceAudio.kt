package mnstudio.apps.mnstreamx.data.caption.root

import mnstudio.apps.mnstreamx.data.caption.direct.DirectHybridFixture
import mnstudio.apps.mnstreamx.domain.caption.AudioWindow
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream

/** Bounded PCM chunks, no decoded whole-file buffer or new audio file on disk. */
internal interface RootEnduranceAudio : AutoCloseable {
    val sampleCount: Long
    fun next(): AudioWindow?
    override fun close() = Unit
}

internal class RootRepeatedAudio(seconds: Int) : RootEnduranceAudio {
    init { require(seconds in 1..300) }
    override val sampleCount = seconds * 16000L
    private val source = DirectHybridFixture.windows()
    private var offset = 0L
    override fun next(): AudioWindow? {
        if (offset >= sampleCount) return null
        val slot = (offset / 32000 % source.size).toInt()
        val within = (offset % 32000).toInt()
        val n = minOf(RootEndurancePolicy.CHUNK_SAMPLES.toLong(), sampleCount - offset).toInt()
        val window = AudioWindow(source[slot].samples.copyOfRange(within, within + n), offset * 1_000_000L / 16000)
        offset += n
        return window
    }
}

/** Strict RIFF PCM16 LE, mono, 16 kHz, 60–300 seconds. Bounded header scanning. */
internal class RootWavAudio private constructor(private val input: DataInputStream,
    override val sampleCount: Long) : RootEnduranceAudio {
    private var offset = 0L
    private val bytes = ByteArray(RootEndurancePolicy.CHUNK_SAMPLES * 2)
    override fun next(): AudioWindow? {
        if (offset == sampleCount) return null
        val count = minOf(bytes.size / 2L, sampleCount - offset).toInt()
        try { input.readFully(bytes, 0, count * 2) }
        catch (_: EOFException) { error("endurance-wav-truncated") }
        val window = AudioWindow(FloatArray(count) { i ->
            (((bytes[i * 2].toInt() and 255) or (bytes[i * 2 + 1].toInt() shl 8)).toShort()) / 32768f
        }, offset * 1_000_000L / 16000)
        offset += count
        return window
    }
    override fun close() = input.close()
    companion object {
        private const val MAX_HEADER = 1_048_576L
        private const val MAX_RIFF = 12_000_000L
        private fun DataInputStream.tag(): String = ByteArray(4).also { readFully(it) }.toString(Charsets.US_ASCII)
        private fun DataInputStream.u16(): Int = readUnsignedByte() or (readUnsignedByte() shl 8)
        private fun DataInputStream.u32(): Long = u16().toLong() or (u16().toLong() shl 16)
        private fun DataInputStream.skipExact(n: Long) {
            var remaining = n
            while (remaining > 0) {
                val skipped = skip(remaining)
                if (skipped > 0) remaining -= skipped else { readUnsignedByte(); remaining-- }
            }
        }
        fun open(stream: InputStream): RootWavAudio {
            val input = DataInputStream(stream.buffered(8192))
            try {
                check(input.tag() == "RIFF") { "endurance-wav-format" }
                val riff = input.u32()
                check(riff in 36..MAX_RIFF && input.tag() == "WAVE") { "endurance-wav-format" }
                var remaining = riff - 4
                var header = 12L
                var fmt = false
                while (remaining >= 8 && header <= MAX_HEADER) {
                    val name = input.tag(); val size = input.u32(); val padded = size + size % 2
                    remaining -= 8; header += 8
                    check(padded <= remaining) { "endurance-wav-format" }
                    if (name == "data") {
                        check(fmt && size % 2 == 0L) { "endurance-wav-format" }
                        check(size / 2 in RootEndurancePolicy.MIN_WAV_SAMPLES..RootEndurancePolicy.MAX_WAV_SAMPLES) {
                            "endurance-wav-duration"
                        }
                        return RootWavAudio(input, size / 2)
                    }
                    check(header + padded <= MAX_HEADER) { "endurance-wav-format" }
                    if (name == "fmt ") {
                        check(!fmt && size >= 16) { "endurance-wav-format" }
                        val format = input.u16(); val channels = input.u16(); val rate = input.u32()
                        val byteRate = input.u32(); val alignment = input.u16(); val bits = input.u16()
                        check(format == 1 && channels == 1 && rate == 16000L && byteRate == 32000L && alignment == 2 && bits == 16) {
                            "endurance-wav-format"
                        }
                        input.skipExact(padded - 16); fmt = true
                    } else input.skipExact(padded)
                    header += padded; remaining -= padded
                }
                error("endurance-wav-format")
            } catch (e: Throwable) {
                try { input.close() } catch (cleanup: Throwable) { e.addSuppressed(cleanup) }
                if (e is EOFException) error("endurance-wav-truncated")
                throw e
            }
        }
    }
}
