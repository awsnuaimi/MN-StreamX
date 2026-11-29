package mnstudio.apps.mnstreamx.domain.caption

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Bounded native record: identifiers and module-relative PCs only. */
internal object CaptionCrashRecord {
    const val SIZE = 168
    val stages = listOf("UNKNOWN", "SERVICE_READY", "VOSK_MODEL", "VOSK_RECOGNIZER",
        "VOSK_DECODE", "VOSK_RELEASE", "BERGAMOT_UNPACK", "BERGAMOT_MODEL",
        "BERGAMOT_TRANSLATE", "BERGAMOT_RELEASE")
    data class Details(val stage: String, val signal: Int, val code: Int, val pid: Int,
        val frames: List<String>)

    fun parse(bytes: ByteArray): Details? {
        if (bytes.size != SIZE || !bytes.copyOfRange(0, 8).contentEquals(
            byteArrayOf(77, 78, 88, 67, 82, 49, 0, 0))) return null
        val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        input.position(8)
        val signal = input.int
        val code = input.int
        val pid = input.int
        val stage = input.int
        if (signal !in setOf(4, 6, 7, 8, 11) || pid <= 0 || stage !in stages.indices) return null
        val offsets = listOf(input.long, input.long)
        val frames = buildList {
            repeat(2) { index ->
                val name = ByteArray(64).also(input::get)
                val end = name.indexOf(0).takeIf { it >= 0 } ?: return null
                val library = name.decodeToString(0, end)
                if (library.isNotBlank()) {
                    if (library.any { !it.isLetterOrDigit() && it !in "._!+-" } || offsets[index] < 0) return null
                    add("$library +0x${offsets[index].toString(16)} " + if (index == 0) "pc" else "lr")
                }
            }
        }
        return Details(stages[stage], signal, code, pid, frames)
    }
}