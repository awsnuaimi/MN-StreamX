package mnstudio.apps.mnstreamx.data.caption.direct

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** Allowlisted immutable model descriptor. No APK, arbitrary URL or token is accepted. */
internal data class GitHubModelAsset private constructor(val url: String, val bytes: Long, val sha256: String) {
    fun copyVerified(input: InputStream, output: OutputStream, active: () -> Unit = {},
                     progress: (Long, Long) -> Unit = { _, _ -> }) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            active()
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            require(total <= bytes) { "Download zu groß." }
            output.write(buffer, 0, count)
            digest.update(buffer, 0, count)
            progress(total, bytes)
        }
        active()
        val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        require(total == bytes && actual == sha256) { "ZIP-Größe oder SHA-256 stimmt nicht." }
    }

    companion object {
        const val TAG = "model-pl-ar-v1"
        const val NAME = "MN-StreamX-Direct-PL-AR-Model.zip"
        const val PINNED_BYTES = 239282134L
        const val PINNED_SHA = "3e723e421b8a7a2c3b9cb94bb1121418b338b073df9c7c27ec1d4be6df7c594c"
        fun checked(repository: String, url: String, bytes: Long, digest: String): GitHubModelAsset {
            require(Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}").matches(repository) &&
                repository.substringAfter('/') !in setOf(".", ".."))
            require(url == "https://github.com/$repository/releases/download/$TAG/$NAME") { "Ungültiger Modell-Link." }
            require(bytes in 1..DirectLabPolicy.MAX_ARCHIVE_BYTES && Regex("sha256:[0-9a-f]{64}").matches(digest)) {
                "Ungültige Modell-Größe oder Prüfsumme."
            }
            return GitHubModelAsset(url, bytes, digest.substringAfter(':'))
        }
    }
}