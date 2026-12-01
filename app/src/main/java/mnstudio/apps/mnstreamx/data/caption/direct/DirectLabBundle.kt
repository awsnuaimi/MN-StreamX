package mnstudio.apps.mnstreamx.data.caption.direct

import com.google.gson.JsonParser
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/** Flat, bounded archive; no extraction of arbitrary paths or external model weights. */
internal object DirectLabBundle {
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
            DirectLabPolicy.graphs[name]?.let { require(it.bytes == size && it.sha256 == expected) { "Wrong Phase 5 graph: $name" } }
            require(hash(file) == expected) { "SHA-256 mismatch: $name" }
            total += size
        }
        require(seen == DirectLabPolicy.names - "manifest.json" && total == manifest.get("total_bytes").asLong &&
            total <= DirectLabPolicy.MAX_ARCHIVE_BYTES)
    }

    fun install(input: InputStream, folder: File) {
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
                            }
                        }
                        zip.closeEntry()
                    }
                }
                verify(staging)
                check(staging.renameTo(folder)) { "Cannot commit model" }
            } finally { if (staging.exists()) staging.deleteRecursively() }
        }
    }
}