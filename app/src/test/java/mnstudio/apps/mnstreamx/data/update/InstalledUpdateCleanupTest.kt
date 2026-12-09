package mnstudio.apps.mnstreamx.data.update

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class InstalledUpdateCleanupTest {
    @Test fun deletesOnlyOwnedCompletedApksAtOrBelowInstalledVersion() {
        val root = Files.createTempDirectory("update-cleanup-test").toFile()
        try {
            val old = root.resolve("update-100-0123456789abcdef.apk").apply { writeText("old") }
            val installed = root.resolve("update-101-0123456789abcdef.apk").apply { writeText("current") }
            val future = root.resolve("update-102-0123456789abcdef.apk").apply { writeText("future") }
            val part = root.resolve("update-101.part").apply { writeText("active") }
            val unrelated = root.resolve("other.apk").apply { writeText("unrelated") }
            val folder = root.resolve("update-99-0123456789abcdef.apk").apply { mkdir() }
            val target = root.resolve("keep.txt").apply { writeText("keep") }
            val link = root.resolve("update-98-0123456789abcdef.apk")
            Files.createSymbolicLink(link.toPath(), target.toPath())
            assertEquals(0, InstalledUpdateCleanup.clean(root, 0))
            assertEquals(2, InstalledUpdateCleanup.clean(root, 101))
            assertFalse(old.exists()); assertFalse(installed.exists())
            assertTrue(listOf(future, part, unrelated, folder, target, link).all { it.exists() })
            assertEquals(0, InstalledUpdateCleanup.clean(root, 101))
        } finally { root.deleteRecursively() }
    }
}
