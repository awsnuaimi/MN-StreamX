package mnstudio.apps.mnstreamx.data.update

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** Only completed, app-named APKs whose version is already installed or obsolete.
 * Never touch future versions, partial downloads, links or unrelated files. No recursive deletion.
 * Runs once at main-process startup, off the UI thread. */
internal object InstalledUpdateCleanup {
    private val ownedName = Regex("update-([1-9][0-9]{0,9})-[0-9a-f]{16}\\.apk")

    fun clean(directory: File, installedVersion: Long): Int {
        if (installedVersion <= 0L || !Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) return 0
        val entries = directory.listFiles() ?: return 0
        var removed = 0
        for (file in entries) {
            val version = ownedName.matchEntire(file.name)?.groupValues?.get(1)?.toLongOrNull() ?: continue
            if (version > installedVersion || !Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) continue
            // Use the entry path itself, never follow an external target.
            if (file.delete()) removed++
        }
        return removed
    }
}
