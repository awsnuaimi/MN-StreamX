package mnstudio.apps.mnstreamx.data.caption

import android.content.Context
import mnstudio.apps.mnstreamx.domain.caption.CaptionCrashRecord
import java.io.File
import java.util.UUID

/** Per-run files prevent an earlier worker's crash from being attributed to a new run. */
internal class CaptionNativeCrashFiles(context: Context) {
    val token: String = UUID.randomUUID().toString().replace("-", "")
    private val file = resolve(context, token)
    fun read(): CaptionCrashRecord.Details? = try {
        file?.takeIf { it.length() == CaptionCrashRecord.SIZE.toLong() }
            ?.inputStream()?.use { input ->
                val bytes = ByteArray(CaptionCrashRecord.SIZE)
                var offset = 0
                while (offset < bytes.size) {
                    val count = input.read(bytes, offset, bytes.size - offset)
                    if (count <= 0) return@use null
                    offset += count
                }
                CaptionCrashRecord.parse(bytes)
            }
    } catch (_: Exception) { null }
    fun clear() { try { file?.delete() } catch (_: SecurityException) { } }

    companion object {
        fun resolve(context: Context, token: String?): File? = try {
            if (token == null || !token.matches(Regex("[0-9a-f]{32}"))) null
            else context.noBackupFilesDir.resolve("caption_native").let { folder ->
                if (folder.isDirectory || folder.mkdirs()) File(folder, "$token.bin") else null
            }
        } catch (_: Exception) { null }
    }
}