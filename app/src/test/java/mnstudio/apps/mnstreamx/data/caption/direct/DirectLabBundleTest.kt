package mnstudio.apps.mnstreamx.data.caption.direct

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DirectLabBundleTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun archive(name: String, data: ByteArray): ByteArrayInputStream {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry(name)); zip.write(data); zip.closeEntry()
        }
        return ByteArrayInputStream(bytes.toByteArray())
    }
    @Test fun rejectsTraversalAndCleansStaging() {
        val root = temporary.newFolder()
        val model = root.resolve("model")
        assertTrue(runCatching { DirectLabBundle.install(archive("../escape", byteArrayOf(1)), model) }.isFailure)
        assertFalse(root.resolve("escape").exists())
        assertFalse(model.exists())
        assertFalse(root.resolve("model.incoming").exists())
    }
    @Test fun incompleteArchiveNeverBecomesInstalledModel() {
        val root = temporary.newFolder()
        val model = root.resolve("model")
        assertTrue(runCatching { DirectLabBundle.install(archive("manifest.json", "{}".toByteArray()), model) }.isFailure)
        assertFalse(model.exists())
        assertFalse(root.resolve("model.incoming").exists())
    }
    @Test fun existingModelIsNotOverwritten() {
        val model = temporary.newFolder("model")
        val original = model.resolve("keep").apply { writeText("old") }
        assertTrue(runCatching { DirectLabBundle.install(archive("manifest.json", "{}".toByteArray()), model) }.isFailure)
        assertEquals("old", original.readText())
    }
    @Test fun incompleteTransferCannotCommitAndRemovesStaging() {
        val root = temporary.newFolder()
        val model = root.resolve("model")
        var invoked = false
        val result = runCatching {
            DirectLabBundle.install(archive("manifest.json", "{}".toByteArray()), model,
                beforeCommit = { invoked = true; throw java.io.EOFException("Incomplete upload") })
        }
        assertTrue(invoked)
        assertTrue(result.isFailure)
        assertFalse(model.exists())
        assertFalse(root.resolve("model.incoming").exists())
    }
}