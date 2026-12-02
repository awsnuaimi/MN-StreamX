package mnstudio.apps.mnstreamx.data.caption.direct

import com.google.gson.JsonParser
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/** Flat, bounded archive; no extraction of arbitrary paths or external model weights. */
internal object DirectLabBundle {
    private val pinnedMetadata = mapOf(
        "LICENSE" to DirectLabPolicy.Graph(11358L, "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30"),
        "NOTICE" to DirectLabPolicy.Graph(200L, "4900d79b8165a12287dba86664e319ab36c903a2a72a68b43c70f675f596f215"),
        "UPSTREAM-README.md" to DirectLabPolicy.Graph(2225L, "180e94a3eb1d7c50f9e15be4ec8eb33ab262339c6b261a8afd276c2ca47df663"),
        "config.json" to DirectLabPolicy.Graph(1146L, "c8fddaa0c1a3582d6557b6db3ec4787c656381499fb2085789bac846557cfe89"),
        "source.spm" to DirectLabPolicy.Graph(813819L, "aa7414850c3196a1a2f4d07b4ce7e5bcfe39d56b82447e7e3a41e1c661979203"),
        "target.spm" to DirectLabPolicy.Graph(896962L, "b518864afe9d275d6c6901d80876edcebdabf5dd782df642dd4286e01b53aab2"),
        "tokenizer_config.json" to DirectLabPolicy.Graph(44L, "355d27f5bf218b8f52fb107b3b5b98e9f24accbc5686e6121510257a3102db20"),
        "vocab.json" to DirectLabPolicy.Graph(2197005L, "37cf08e2dbc58748d19312c2982024ea51551be014eb47756dea5c8e0c91707a")
    )

    private fun hash(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    fun verify(folder: File) {
        require(folder.listFiles()?.map { it.name }?.toSet() == DirectLabPolicy.names) { "Unexpected model files" }
        for (name in DirectLabPolicy.names) {
            val file = folder.resolve(name)
            require(file.isFile && file.length() in 1..DirectLabPolicy.limit(name)) { "Invalid size: $name" }
        }
        val manifest = folder.resolve("manifest.json").reader().use { JsonParser.parseReader(it).asJsonObject }
        require(manifest.get("schema").asInt == 1 && manifest.get("experimental").asBoolean &&
            manifest.get("source").asString == "pl" && manifest.get("target").asString == "ar" &&
            manifest.get("revision").asString == DirectLabPolicy.REVISION &&
            manifest.get("upstream").asString == "Helsinki-NLP/opus-mt-pl-ar" &&
            manifest.get("quantization").asString == "dynamic-uint8-weights" &&
            manifest.get("target_prefix").asString == DirectLabPolicy.PREFIX)
        val entries = manifest.getAsJsonArray("assets")
        val seen = HashSet<String>()
        var total = 0L
        for (entry in entries) {
            val asset = entry.asJsonObject
            val name = asset.get("path").asString
            require(name != "manifest.json" && name in DirectLabPolicy.names && seen.add(name))
            val file = folder.resolve(name)
            val size = asset.get("bytes").asLong
            val expected = asset.get("sha256").asString
            require(size == file.length() && expected.matches(Regex("[0-9a-f]{64}")))
            val pinned = checkNotNull(DirectLabPolicy.graphs[name] ?: pinnedMetadata[name])
            require(pinned.bytes == size && pinned.sha256 == expected) { "Wrong Phase 5 asset: $name" }
            require(hash(file) == expected) { "SHA-256 mismatch: $name" }
            total += size
        }
        require(seen == DirectLabPolicy.names - "manifest.json" && total == manifest.get("total_bytes").asLong &&
            total <= DirectLabPolicy.MAX_ARCHIVE_BYTES)
    }

    fun install(
        input: InputStream, folder: File,
        progress: (Long) -> Unit = {}, beforeCommit: () -> Unit = {}
    ) {
        input.use { stream ->
            require(!folder.exists()) { "Remove old model before importing" }
            val parent = checkNotNull(folder.parentFile)
            check(parent.isDirectory || parent.mkdirs())
            require(parent.usableSpace > DirectLabPolicy.MAX_ARCHIVE_BYTES + 32 * DirectLabPolicy.MIB) { "Not enough storage" }
            val staging = parent.resolve("${folder.name}.incoming")
            check(!staging.exists() || staging.deleteRecursively())
            check(staging.mkdir())
            try {
                val seen = HashSet<String>()
                var total = 0L
                ZipInputStream(stream.buffered()).use { zip ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        val name = entry.name
                        require(!entry.isDirectory && name in DirectLabPolicy.names && seen.add(name)) { "Unexpected ZIP entry: $name" }
                        val limit = DirectLabPolicy.limit(name)
                        var size = 0L
                        staging.resolve(name).outputStream().buffered().use { output ->
                            while (true) {
                                val n = zip.read(buffer)
                                if (n < 0) break
                                size += n; total += n
                                require(size <= limit && total <= DirectLabPolicy.MAX_ARCHIVE_BYTES) { "ZIP size limit" }
                                output.write(buffer, 0, n)
                                progress(total)
                            }
                        }
                        zip.closeEntry()
                    }
                }
                beforeCommit()
                verify(staging)
                check(staging.renameTo(folder)) { "Cannot commit model" }
            } finally { if (staging.exists()) staging.deleteRecursively() }
        }
    }
}