package mnstudio.apps.mnstreamx.domain.diagnostics

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class AppStorageBreakdownTest {
    @Test fun scansOnlyPrivateFilesAndSkipsSymlinks() {
        val root = Files.createTempDirectory("storage-test")
        val outside = Files.createTempFile("outside", ".bin")
        try {
            Files.write(outside, ByteArray(100))
            Files.createDirectories(root.resolve("files/nested"))
            Files.createDirectories(root.resolve("cache"))
            Files.write(root.resolve("files/nested/data"), ByteArray(12))
            Files.write(root.resolve("cache/image"), ByteArray(23))
            Files.write(root.resolve("other"), ByteArray(4))
            Files.createSymbolicLink(root.resolve("files/link"), outside)
            val snapshot = AppStorageScanner.scan(root)
            assertEquals(12L, snapshot.bytes[AppStorageArea.FILES])
            assertEquals(23L, snapshot.bytes[AppStorageArea.CACHE])
            assertEquals(4L, snapshot.bytes[AppStorageArea.OTHER])
            assertFalse(snapshot.partial)
            assertTrue(AppStorageScanner.scan(root, 1).partial)
        } finally {
            root.toFile().deleteRecursively()
            Files.deleteIfExists(outside)
        }
    }
}