package mnstudio.apps.mnstreamx.data.caption.direct

import com.google.gson.JsonParser
import mnstudio.apps.mnstreamx.data.update.GitHubUpdateFeed
import mnstudio.apps.mnstreamx.data.update.UpdateHttp
import mnstudio.apps.mnstreamx.domain.update.UpdateFailure
import mnstudio.apps.mnstreamx.domain.update.UpdateIssue
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.ByteArrayOutputStream
import java.io.File

/** Separate model catalog: never calls the APK update selector or installer. */
internal class GitHubModelFiles(private val repository: String, private val http: UpdateHttp = UpdateHttp()) {
    suspend fun available(): List<GitHubModelAsset> {
        require(GitHubUpdateFeed.validRepository(repository)) { "GitHub-Repository nicht konfiguriert." }
        val url = "https://api.github.com/".toHttpUrl().newBuilder()
            .addPathSegments("repos/$repository/releases/tags").addPathSegment(GitHubModelAsset.TAG).build()
        val json = try {
            http.get(url) { response, active ->
                val body = checkNotNull(response.body)
                val limit = 512 * 1024
                require(body.contentLength() <= limit)
                val output = ByteArrayOutputStream()
                body.byteStream().use { input ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        active()
                        val n = input.read(buffer)
                        if (n < 0) break
                        require(output.size() + n <= limit)
                        output.write(buffer, 0, n)
                    }
                }
                output.toString(Charsets.UTF_8.name())
            }
        } catch (e: UpdateFailure) {
            if (e.issue == UpdateIssue.NO_RELEASE) return emptyList()
            throw e
        }
        val release = JsonParser.parseString(json).asJsonObject
        require(!release["draft"].asBoolean && release["prerelease"].asBoolean &&
            release["tag_name"].asString == GitHubModelAsset.TAG) { "Ungültige Modell-Veröffentlichung." }
        val assets = release.getAsJsonArray("assets").map { it.asJsonObject }
            .filter { it["name"]?.asString == GitHubModelAsset.NAME }
        if (assets.isEmpty()) return emptyList()
        require(assets.size == 1) { "Doppelte Modell-Datei." }
        val asset = assets.single()
        require(asset["state"].asString == "uploaded") { "Modell noch nicht verfügbar." }
        val model = GitHubModelAsset.checked(repository, asset["browser_download_url"].asString,
            asset["size"].asLong, asset["digest"]?.asString.orEmpty())
        require(model.bytes == GitHubModelAsset.PINNED_BYTES && model.sha256 == GitHubModelAsset.PINNED_SHA) {
            "GitHub-Modell stimmt nicht mit der geprüften Phase-5-ZIP überein."
        }
        return listOf(model)
    }

    suspend fun download(asset: GitHubModelAsset, directory: File, progress: (Long, Long) -> Unit): File {
        require(directory.isDirectory || directory.mkdirs()) { "Speicherordner nicht verfügbar." }
        val destination = directory.resolve("github-model.zip.part")
        if (destination.exists()) check(destination.delete()) { "Alte Teildatei kann nicht gelöscht werden." }
        require(directory.usableSpace >= asset.bytes + DirectLabPolicy.MAX_ARCHIVE_BYTES + 32 * DirectLabPolicy.MIB) {
            "Nicht genug freier Speicher für Download und Installation."
        }
        try {
            http.get(asset.url.toHttpUrl()) { response, active ->
                val body = response.body ?: throw UpdateFailure(UpdateIssue.INTEGRITY)
                if (body.contentLength() >= 0 && body.contentLength() != asset.bytes) throw UpdateFailure(UpdateIssue.INTEGRITY)
                body.byteStream().use { input ->
                    destination.outputStream().buffered().use { output ->
                        try { asset.copyVerified(input, output, active, progress) }
                        catch (_: IllegalArgumentException) { throw UpdateFailure(UpdateIssue.INTEGRITY) }
                    }
                }
                true
            }
            return destination
        } catch (e: Exception) {
            destination.delete()
            throw e
        }
    }
}