package mnstudio.apps.mnstreamx.domain.diagnostics

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

enum class AppStorageArea { FILES, CACHE, NO_BACKUP, DATABASES, PREFERENCES, CODE_CACHE, OTHER }
data class AppStorageBreakdown(val bytes: Map<AppStorageArea, Long>, val entries: Int, val partial: Boolean)

/** Logical file sizes inside the private data directory only. No path is exported. */
internal object AppStorageScanner {
    private const val ENTRY_LIMIT = 4_096
    private const val DEPTH_LIMIT = 16
    fun scan(root: Path, limit: Int = ENTRY_LIMIT): AppStorageBreakdown {
        require(limit in 1..ENTRY_LIMIT)
        val bytes = linkedMapOf<AppStorageArea, Long>()
        var entries = 0
        var partial = false
        fun visit(path: Path, area: AppStorageArea, depth: Int) {
            if (entries >= limit || depth > DEPTH_LIMIT) { partial = true; return }
            entries++
            try {
                val attr = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (attr.isRegularFile) {
                    val previous = bytes[area] ?: 0L
                    bytes[area] = previous + attr.size().coerceIn(0L, Long.MAX_VALUE - previous)
                } else if (attr.isDirectory) {
                    Files.newDirectoryStream(path).use { children ->
                        for (child in children) {
                            if (entries >= limit) { partial = true; break }
                            visit(child, area, depth + 1)
                        }
                    }
                }
            } catch (_: IOException) { partial = true }
              catch (_: RuntimeException) { partial = true }
        }
        try {
            Files.newDirectoryStream(root).use { children ->
                for (child in children) {
                    if (entries >= limit) { partial = true; break }
                    val area = when (child.fileName.toString()) {
                        "files" -> AppStorageArea.FILES
                        "cache" -> AppStorageArea.CACHE
                        "no_backup" -> AppStorageArea.NO_BACKUP
                        "databases" -> AppStorageArea.DATABASES
                        "shared_prefs" -> AppStorageArea.PREFERENCES
                        "code_cache" -> AppStorageArea.CODE_CACHE
                        else -> AppStorageArea.OTHER
                    }
                    visit(child, area, 1)
                }
            }
        } catch (_: IOException) { partial = true }
          catch (_: RuntimeException) { partial = true }
        return AppStorageBreakdown(AppStorageArea.values().associateWith { bytes[it] ?: 0L }, entries, partial)
    }
}