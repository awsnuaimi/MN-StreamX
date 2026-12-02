package mnstudio.apps.mnstreamx.data.caption.direct

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import java.io.File

/** Read-only model browser. The ZIP importer still validates every pinned asset. */
internal object DirectLabFiles {
    data class Root(val label: String, val directory: File)
    data class Page(val entries: List<File>, val offset: Int, val total: Int)
    const val PAGE_SIZE = 12
    private val filename = Regex("MN-StreamX-Direct-PL-AR-Model(?:[ _-]*\\(?[0-9]+\\)?)?\\.zip", RegexOption.IGNORE_CASE)

    fun isZip(file: File): Boolean = file.extension.equals("zip", ignoreCase = true) &&
        file.isFile && file.canRead() &&
        file.length() in 1..(DirectLabPolicy.MAX_ARCHIVE_BYTES + 2 * DirectLabPolicy.MIB)

    fun matches(file: File): Boolean = filename.matches(file.name) && isZip(file)

    @Suppress("DEPRECATION") // Storage access remains subject to Android scoped storage.
    fun roots(context: Context): List<Root> {
        val roots = linkedMapOf<String, Root>()
        fun add(label: String, file: File?) {
            if (file == null) return
            val canonical = try { file.canonicalFile } catch (_: Exception) { return }
            roots.putIfAbsent(canonical.path, Root(label, canonical))
        }
        add("Downloads", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS))
        add("Interner Speicher", Environment.getExternalStorageDirectory())
        val storage = context.getSystemService(StorageManager::class.java)
        context.getExternalFilesDirs(null).forEachIndexed { index, dir ->
            if (dir == null) return@forEachIndexed
            add(if (index == 0) "MN StreamX – Dateien" else "USB / SD – App-Dateien $index", dir)
            if (index > 0) {
                // Android 10 does not expose StorageVolume.directory yet.
                val android = dir.parentFile?.parentFile?.parentFile
                if (android?.name == "Android" && dir.parentFile?.parentFile?.name == "data") {
                    add("USB / SD – Speicher $index", android.parentFile)
                }
            }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            storage?.storageVolumes?.forEach { volume ->
                if (!volume.isPrimary) add("USB / SD – ${volume.getDescription(context)}", volume.directory)
            }
        }
        return roots.values.toList()
    }

    /** Canonical containment prevents navigating outside a selected root, including via symlinks. */
    fun contains(root: File, child: File): Boolean = try {
        val base = root.canonicalFile.toPath()
        child.canonicalFile.toPath().startsWith(base)
    } catch (_: Exception) { false }

    fun page(root: File, directory: File, requestedOffset: Int = 0): Page {
        require(contains(root, directory)) { "Speicherort nicht zulässig." }
        require(directory.isDirectory && directory.canRead()) { "Ordner nicht lesbar: ${directory.path}" }
        val entries = checkNotNull(directory.listFiles()) { "Android verweigert den Zugriff auf diesen Ordner." }
            .asSequence()
            .filter { !it.name.startsWith(".") && contains(root, it) }
            .filter { it.isDirectory || isZip(it) }
            .sortedWith(compareBy<File> { !it.isDirectory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
            .toList()
        val offset = requestedOffset.coerceAtLeast(0).coerceAtMost(((entries.size - 1).coerceAtLeast(0) / PAGE_SIZE) * PAGE_SIZE)
        return Page(entries.drop(offset).take(PAGE_SIZE), offset, entries.size)
    }

    fun find(context: Context): List<File> {
        val directories = roots(context).flatMap { root ->
            listOf(root.directory, root.directory.resolve(Environment.DIRECTORY_DOWNLOADS), root.directory.resolve("Downloads"))
        } + context.getExternalFilesDirs(Environment.DIRECTORY_DOWNLOADS).filterNotNull() + context.filesDir
        return directories.distinct().flatMap { dir ->
            try { dir.listFiles()?.filter(::matches).orEmpty() } catch (_: SecurityException) { emptyList() }
        }.distinctBy { it.absolutePath }.sortedByDescending { it.lastModified() }.take(12)
    }
}