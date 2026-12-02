package mnstudio.apps.mnstreamx.data.caption.direct

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DirectLabFilesTest {
    private fun withRoot(test: (File) -> Unit) {
        val root = Files.createTempDirectory("direct-browser").toFile()
        try { test(root) } finally { root.deleteRecursively() }
    }

    @Test fun directoriesFirstAndOnlyReadableZipFiles() = withRoot { root ->
        root.resolve("zFolder").mkdir()
        root.resolve("a.ZIP").writeText("zip")
        root.resolve("b.txt").writeText("other")
        root.resolve("empty.zip").createNewFile()
        root.resolve(".hidden").mkdir()
        assertEquals(listOf("zFolder", "a.ZIP"), DirectLabFiles.page(root, root).entries.map { it.name })
    }

    @Test fun paginationDoesNotLoseEntries() = withRoot { root ->
        repeat(27) { root.resolve("file%02d.zip".format(it)).writeText("zip") }
        val pages = listOf(0, 12, 24).map { DirectLabFiles.page(root, root, it) }
        assertEquals(listOf(12, 12, 3), pages.map { it.entries.size })
        assertEquals(27, pages.flatMap { it.entries }.distinct().size)
        assertEquals(24, DirectLabFiles.page(root, root, Int.MAX_VALUE).offset)
        assertEquals(0, DirectLabFiles.page(root, root, -1).offset)
    }

    @Test fun siblingAndParentAreOutsideRoot() = withRoot { parent ->
        val root = parent.resolve("storage").apply { mkdir() }
        val sibling = parent.resolve("storage-other").apply { mkdir() }
        assertFalse(DirectLabFiles.contains(root, parent))
        assertFalse(DirectLabFiles.contains(root, sibling))
        assertTrue(DirectLabFiles.contains(root, root.resolve("inside")))
        assertTrue(runCatching { DirectLabFiles.page(root, sibling) }.isFailure)
    }

    @Test fun inaccessibleOrMissingFolderIsNotReportedAsEmpty() = withRoot { root ->
        assertTrue(runCatching { DirectLabFiles.page(root, root.resolve("missing")) }.isFailure)
        assertEquals(0, DirectLabFiles.page(root, root).total)
    }

    @Test fun automaticSearchKeepsModelNamePattern() = withRoot { root ->
        val model = root.resolve("MN-StreamX-Direct-PL-AR-Model (1).zip").apply { writeText("zip") }
        val renamed = root.resolve("renamed.zip").apply { writeText("zip") }
        assertTrue(DirectLabFiles.matches(model))
        assertFalse(DirectLabFiles.matches(renamed))
        assertTrue(DirectLabFiles.isZip(renamed))
    }
    @Test fun renamedModelAppearsAfterExactName() = withRoot { root ->
        val renamed = root.resolve("downloaded.zip").apply { writeText("zip") }
        val exact = root.resolve("MN-StreamX-Direct-PL-AR-Model.zip").apply { writeText("zip") }
        val empty = root.resolve("empty.zip").apply { createNewFile() }
        assertEquals(listOf(exact, renamed), DirectLabFiles.rankCandidates(listOf(renamed, empty, exact, renamed)))
    }

    @Test fun invalidZipSizeIsReportedSeparately() = withRoot { root ->
        root.resolve("empty.zip").createNewFile()
        root.resolve("valid.ZIP").writeText("zip")
        val page = DirectLabFiles.page(root, root)
        assertEquals(1, page.invalidSizeZips)
        assertEquals(0, page.unreadableZips)
        assertEquals(1, page.total)
    }
}