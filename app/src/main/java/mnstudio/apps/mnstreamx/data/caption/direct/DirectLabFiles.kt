package mnstudio.apps.mnstreamx.data.caption.direct

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import java.io.File

/** Only searches readable paths; never requests all-files access. */
internal object DirectLabFiles {
    private val filename = Regex("MN-StreamX-Direct-PL-AR-Model(?:[ _-]*\\(?[0-9]+\\)?)?\\.zip", RegexOption.IGNORE_CASE)

    fun matches(file: File): Boolean = filename.matches(file.name) && file.isFile && file.canRead() &&
        file.length() in 1..(DirectLabPolicy.MAX_ARCHIVE_BYTES + 2 * DirectLabPolicy.MIB)

    @Suppress("DEPRECATION") // Public downloads may still be readable on older TV firmware.
    fun find(context: Context): List<File> {
        val roots = linkedSetOf<File>()
        roots += Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        roots += context.filesDir
        context.getExternalFilesDirs(null).filterNotNull().forEach { dir ->
            roots += dir
            roots += dir.resolve(Environment.DIRECTORY_DOWNLOADS)
        }
        context.getExternalFilesDirs(Environment.DIRECTORY_DOWNLOADS).filterNotNull().forEach { roots += it }
        if (Build.VERSION.SDK_INT >= 30) {
            val storage = context.getSystemService(StorageManager::class.java)
            storage?.storageVolumes?.forEach { volume ->
                volume.directory?.let { dir ->
                    roots += dir
                    roots += dir.resolve(Environment.DIRECTORY_DOWNLOADS)
                    roots += dir.resolve("Downloads")
                }
            }
        }
        return roots.flatMap { dir ->
            try { dir.listFiles()?.filter(::matches).orEmpty() } catch (_: SecurityException) { emptyList() }
        }.distinctBy { it.absolutePath }.sortedByDescending { it.lastModified() }.take(12)
    }
}