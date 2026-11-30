package mnstudio.apps.mnstreamx.data.caption

import java.io.File

internal fun interface BergamotModelSource {
    suspend fun prepare(pack: BergamotPack, progress: (Int) -> Unit): File
}

internal interface BergamotRuntime {
    fun create(model: String, vocabulary: String, shortlist: String): Long
    fun translate(handle: Long, text: String, budgetMillis: Int): String
    fun cancel(handle: Long)
    fun release(handle: Long)
}