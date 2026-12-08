package mnstudio.apps.mnstreamx.domain.diagnostics

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

enum class AppStorageArea { FILES, CACHE, NO_BACKUP, DATABASES, PREFERENCES, CODE_CACHE, OTHER }
enum class AppStorageDetail {
    SPEECH_MODELS, DIRECT_TRANSLATION, RESIDENT_LAB, CAPTION_NATIVE, HOME_CATALOG, LIVE_MEMORY, NO_BACKUP_OTHER,
    IMAGE_CACHE, LIVE_FRAMES, EPG_CACHE, VOD_CACHE, UPDATE_CACHE, REPORT_CACHE, CACHE_OTHER
}
data class AppStorageBreakdown(val bytes: Map<AppStorageArea, Long>, val entries: Int, val partial: Boolean,
    val details: Map<AppStorageDetail, Long> = emptyMap())

/** Logical file sizes inside the private data directory only. No path is exported. */
internal object AppStorageScanner {
    private const val ENTRY_LIMIT = 4_096
    private const val DEPTH_LIMIT = 16
    fun scan(root: Path, limit: Int = ENTRY_LIMIT): AppStorageBreakdown {
        require(limit in 1..ENTRY_LIMIT)
        val bytes = linkedMapOf<AppStorageArea, Long>()
        val details = linkedMapOf<AppStorageDetail, Long>()
        var entries = 0
        var partial = false
        fun detail(area: AppStorageArea, name: String): AppStorageDetail? = when (area) {
            AppStorageArea.NO_BACKUP -> when (name) {
                "caption-models" -> AppStorageDetail.SPEECH_MODELS
                "direct-lab" -> AppStorageDetail.DIRECT_TRANSLATION
                "root-caption-lab" -> AppStorageDetail.RESIDENT_LAB
                "caption_native" -> AppStorageDetail.CAPTION_NATIVE
                "home_catalog_v24.bin", "home_catalog_v24.bin.bak", "home_catalog_v24.bin.new" -> AppStorageDetail.HOME_CATALOG
                "live_format_s5.bin", "live_format_audit_s51.bin", "live_stability_s2.bin", "live_playback_history.bin",
                "live_format_s5.bin.bak", "live_format_audit_s51.bin.bak", "live_stability_s2.bin.bak", "live_playback_history.bin.bak",
                "live_format_s5.bin.new", "live_format_audit_s51.bin.new", "live_stability_s2.bin.new", "live_playback_history.bin.new" -> AppStorageDetail.LIVE_MEMORY
                else -> AppStorageDetail.NO_BACKUP_OTHER
            }
            AppStorageArea.CACHE -> when (name) {
                "image_cache" -> AppStorageDetail.IMAGE_CACHE
                "live-hero-frames-v2" -> AppStorageDetail.LIVE_FRAMES
                "xtream-epg-v1" -> AppStorageDetail.EPG_CACHE
                "vod_catalog_v1" -> AppStorageDetail.VOD_CACHE
                "app-updates" -> AppStorageDetail.UPDATE_CACHE
                "diagnostic-reports" -> AppStorageDetail.REPORT_CACHE
                else -> AppStorageDetail.CACHE_OTHER
            }
            else -> null
        }
        fun visit(path: Path, area: AppStorageArea, depth: Int, inherited: AppStorageDetail? = null) {
            val bucket = if (depth == 2) detail(area, path.fileName.toString()) else inherited
            if (entries >= limit || depth > DEPTH_LIMIT) { partial = true; return }
            entries++
            try {
                val attr = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (attr.isRegularFile) {
                    val previous = bytes[area] ?: 0L
                    bytes[area] = previous + attr.size().coerceIn(0L, Long.MAX_VALUE - previous)
                    if (bucket != null) {
                        val before = details[bucket] ?: 0L
                        details[bucket] = before + attr.size().coerceIn(0L, Long.MAX_VALUE - before)
                    }
                } else if (attr.isDirectory) {
                    Files.newDirectoryStream(path).use { children ->
                        for (child in children) {
                            if (entries >= limit) { partial = true; break }
                            visit(child, area, depth + 1, bucket)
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
        return AppStorageBreakdown(AppStorageArea.values().associateWith { bytes[it] ?: 0L }, entries, partial,
            AppStorageDetail.values().associateWith { details[it] ?: 0L })
    }
}