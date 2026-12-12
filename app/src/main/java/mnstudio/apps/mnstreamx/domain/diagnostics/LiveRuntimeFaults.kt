package mnstudio.apps.mnstreamx.domain.diagnostics

import java.io.IOException
import java.util.ArrayDeque

enum class LiveRuntimeCause { ILLEGAL_STATE, ILLEGAL_ARGUMENT, INDEX, NULL, ARITHMETIC, IO, MEMORY, OTHER, NONE }
enum class LiveRuntimeState { IDLE, BUFFERING, READY, ENDED, UNKNOWN }
enum class LiveRuntimeCodec { AVC, HEVC, AV1, OTHER, NONE }
enum class LiveRuntimeSite { LOAD_CONTROL, CODEC, AUDIO, SOURCE, PLAYER, MEDIA3_OTHER, APP, OTHER, UNKNOWN }

data class LiveRuntimeFault(val atMs: Long, val cause: LiveRuntimeCause, val state: LiveRuntimeState,
    val bufferedMs: Long?, val playing: Boolean, val loading: Boolean, val videoSelected: Boolean,
    val audioSelected: Boolean, val videoDecoderPresent: Boolean, val codec: LiveRuntimeCodec,
    val site: LiveRuntimeSite = LiveRuntimeSite.UNKNOWN, val boundedRetry: Boolean = false)

internal object LiveRuntimeFaults {
    const val LIMIT = 8
    private val recent = ArrayDeque<LiveRuntimeFault>(LIMIT)
    fun cause(error: Throwable?): LiveRuntimeCause {
        var current = error ?: return LiveRuntimeCause.NONE
        for (depth in 1..7) {
            val next = current.cause ?: break
            if (next === current) break
            current = next
        }
        return when (current) {
            is IllegalStateException -> LiveRuntimeCause.ILLEGAL_STATE
            is IllegalArgumentException -> LiveRuntimeCause.ILLEGAL_ARGUMENT
            is IndexOutOfBoundsException -> LiveRuntimeCause.INDEX
            is NullPointerException -> LiveRuntimeCause.NULL
            is ArithmeticException -> LiveRuntimeCause.ARITHMETIC
            is IOException -> LiveRuntimeCause.IO
            is OutOfMemoryError -> LiveRuntimeCause.MEMORY
            else -> LiveRuntimeCause.OTHER
        }
    }
    /** Only an allowlisted category from the first throw-site frame of the deepest
     * cause. No raw class names, stack traces or messages enter the report. */
    fun site(error: Throwable?): LiveRuntimeSite {
        var root = error ?: return LiveRuntimeSite.UNKNOWN
        repeat(7) { val next = root.cause; if (next != null && next !== root) root = next }
        val name = root.stackTrace.take(8).firstOrNull {
            it.className != "androidx.media3.common.util.Assertions" &&
                it.className != "kotlin.jvm.internal.Intrinsics"
        }?.className ?: return LiveRuntimeSite.UNKNOWN
        return when {
            name.startsWith("androidx.media3.exoplayer.DefaultLoadControl") ||
                name.startsWith("mnstudio.apps.mnstreamx.player.controller.LiveLoadControl") -> LiveRuntimeSite.LOAD_CONTROL
            name.startsWith("androidx.media3.exoplayer.mediacodec.") ||
                name.startsWith("androidx.media3.exoplayer.video.") || name.startsWith("android.media.MediaCodec") -> LiveRuntimeSite.CODEC
            name.startsWith("androidx.media3.exoplayer.audio.") -> LiveRuntimeSite.AUDIO
            name.startsWith("androidx.media3.exoplayer.source.") || name.startsWith("androidx.media3.extractor.") ||
                name.startsWith("androidx.media3.exoplayer.hls.") -> LiveRuntimeSite.SOURCE
            name.startsWith("androidx.media3.exoplayer.ExoPlayer") -> LiveRuntimeSite.PLAYER
            name.startsWith("androidx.media3.") -> LiveRuntimeSite.MEDIA3_OTHER
            name.startsWith("mnstudio.apps.mnstreamx.") -> LiveRuntimeSite.APP
            else -> LiveRuntimeSite.OTHER
        }
    }
    fun codec(mime: String?): LiveRuntimeCodec = when (mime) {
        null -> LiveRuntimeCodec.NONE
        "video/avc" -> LiveRuntimeCodec.AVC
        "video/hevc" -> LiveRuntimeCodec.HEVC
        "video/av01" -> LiveRuntimeCodec.AV1
        else -> LiveRuntimeCodec.OTHER
    }
    @Synchronized fun record(fault: LiveRuntimeFault) {
        if (recent.size >= LIMIT) recent.removeLast()
        recent.addFirst(fault.copy(atMs = fault.atMs.coerceIn(0L, 4_102_444_800_000L),
            bufferedMs = fault.bufferedMs?.takeIf { it in 0L..604_800_000L }))
    }
    @Synchronized fun snapshot(): List<LiveRuntimeFault> = recent.toList()
    @Synchronized fun clear() { recent.clear() }
}
