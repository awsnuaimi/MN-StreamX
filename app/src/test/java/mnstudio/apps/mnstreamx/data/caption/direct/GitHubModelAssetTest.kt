package mnstudio.apps.mnstreamx.data.caption.direct

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream

class GitHubModelAssetTest {
    private val repo = "owner/repo"
    private val url = "https://github.com/$repo/releases/download/${GitHubModelAsset.TAG}/${GitHubModelAsset.NAME}"
    private val sha = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    private fun asset() = GitHubModelAsset.checked(repo, url, 3, sha)

    @Test fun streamsAndVerifies() {
        val bytes = "abc".toByteArray()
        val output = ByteArrayOutputStream()
        var seen = 0L
        asset().copyVerified(bytes.inputStream(), output, progress = { n, _ -> seen = n })
        assertArrayEquals(bytes, output.toByteArray())
        assertEquals(3L, seen)
    }
    @Test fun rejectsCorruptOrIncomplete() {
        for (text in listOf("abd", "ab", "abcd")) {
            assertThrows(IllegalArgumentException::class.java) {
                asset().copyVerified(text.byteInputStream(), ByteArrayOutputStream())
            }
        }
    }
    @Test fun rejectsForeignLinksAndMissingDigest() {
        assertThrows(IllegalArgumentException::class.java) { GitHubModelAsset.checked(repo, url.replace("github.com", "example.com"), 3, sha) }
        assertThrows(IllegalArgumentException::class.java) { GitHubModelAsset.checked(repo, url, 3, "") }
        assertThrows(IllegalArgumentException::class.java) { GitHubModelAsset.checked(repo, url, DirectLabPolicy.MAX_ARCHIVE_BYTES + 1, sha) }
    }
}