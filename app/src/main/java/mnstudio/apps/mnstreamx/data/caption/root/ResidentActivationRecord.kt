package mnstudio.apps.mnstreamx.data.caption.root

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import mnstudio.apps.mnstreamx.domain.caption.ResidentActivationReason
import mnstudio.apps.mnstreamx.domain.caption.ResidentActivationSnapshot
import mnstudio.apps.mnstreamx.domain.caption.ResidentActivationState
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Fixed categories and bounded numbers only; no exception messages or model paths. */
internal object ResidentActivationRecord {
    const val FILE_NAME = "resident-activation-v1.json"
    fun write(root: File, value: ResidentActivationSnapshot) {
        check(root.isDirectory || root.mkdirs())
        val data = JsonObject().apply {
            addProperty("schema", 1); addProperty("state", value.state.name)
            addProperty("reason", value.reason.name); addProperty("at_ms", value.atMs)
            addProperty("build_code", value.buildCode)
        }
        val pending = File.createTempFile("activation-", ".incoming", root)
        try {
            pending.outputStream().use { out ->
                out.write(data.toString().toByteArray(Charsets.UTF_8)); out.fd.sync()
            }
            Files.move(pending.toPath(), root.resolve(FILE_NAME).toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { pending.delete() }
    }
    fun read(root: File): ResidentActivationSnapshot? = runCatching {
        val file = root.resolve(FILE_NAME)
        require(file.length() in 1..2048)
        val data = file.reader().use { JsonParser.parseReader(it).asJsonObject }
        fun number(key: String): Long {
            val item = data.getAsJsonPrimitive(key)
            require(item.isNumber && item.asString.matches(Regex("[0-9]{1,13}")))
            return item.asLong
        }
        require(number("schema") == 1L)
        val state = ResidentActivationState.valueOf(data["state"].asString)
        val reason = ResidentActivationReason.valueOf(data["reason"].asString)
        require((state == ResidentActivationState.REFUSED) == (reason != ResidentActivationReason.NONE))
        ResidentActivationSnapshot(state, reason, number("at_ms"), number("build_code"))
    }.getOrNull()
}