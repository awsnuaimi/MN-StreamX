package mnstudio.apps.mnstreamx.domain.caption

import java.io.Serializable

data class CaptionNativeCrash(
    val stage: String = "UNKNOWN",
    val signal: Int = 0,
    val abi: String = "unknown",
    val frames: List<String> = emptyList(),
    val allocationFailure: Boolean = false
) : Serializable {
    fun summary(): String {
        val name = when (signal) {
            4 -> "SIGILL"
            6 -> "SIGABRT"
            7 -> "SIGBUS"
            8 -> "SIGFPE"
            11 -> "SIGSEGV"
            else -> "signal"
        }
        return "$stage | " + (if (signal > 0) "$name ($signal)" else "signal unknown") + " | $abi"
    }

    fun report(): String = buildString {
        appendLine(summary())
        if (allocationFailure) appendLine("native_allocation_failure=true")
        frames.take(12).forEach { appendLine(it) }
    }.trim()
}