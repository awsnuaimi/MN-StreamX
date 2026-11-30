package mnstudio.apps.mnstreamx.data.caption

import androidx.annotation.Keep
@Keep
internal class NativeBergamot : BergamotRuntime {
    external override fun create(model: String, vocabulary: String, shortlist: String): Long
    external override fun translate(handle: Long, text: String, budgetMillis: Int): String
    external override fun cancel(handle: Long)
    external override fun release(handle: Long)
    external fun unpack(source: String, destination: String, expectedBytes: Long)
    companion object { init { System.loadLibrary("mnx-whisper") } }
}