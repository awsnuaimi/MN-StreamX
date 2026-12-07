package mnstudio.apps.mnstreamx.data.diagnostics

import android.content.Context
import android.util.AtomicFile
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import mnstudio.apps.mnstreamx.domain.performance.LiveFormatCooldown
import mnstudio.apps.mnstreamx.domain.performance.LiveFormatMemoryCodec
import mnstudio.apps.mnstreamx.domain.performance.LiveFormatPreference
import mnstudio.apps.mnstreamx.domain.performance.LiveStreamFormatHint
import mnstudio.apps.mnstreamx.domain.performance.isSwitchable

/** One bounded IO worker; no player-thread disk access. Permission is never persisted here. */
internal class DeviceLiveFormatMemory private constructor(context: Context) {
    private val atomic by lazy { AtomicFile(context.noBackupFilesDir.resolve("live_format_s5.bin")) }
    private data class Update(val key: String, val format: LiveStreamFormatHint, val remove: Boolean)
    private val queue = Channel<Update>(32)
    private val cooldown = LiveFormatCooldown()
    @Volatile private var published: Map<String, LiveFormatPreference> = emptyMap()
    init {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            val values = read().toMutableMap()
            published = values.toMap()
            for (update in queue) {
                val now = System.currentTimeMillis()
                values.entries.removeAll { !LiveFormatMemoryCodec.fresh(it.value, now) }
                if (update.remove) {
                    if (values[update.key]?.format == update.format) values.remove(update.key)
                } else if (now > 0) values[update.key] = LiveFormatPreference(update.format, now)
                while (values.size > LiveFormatMemoryCodec.LIMIT) {
                    val oldest = values.minByOrNull { it.value.at } ?: break
                    values.remove(oldest.key)
                }
                val snapshot = values.toMap()
                published = snapshot
                write(snapshot)
            }
        }
    }
    fun lookup(key: String): LiveStreamFormatHint? = published[key]
        ?.takeIf { LiveFormatMemoryCodec.fresh(it, System.currentTimeMillis()) }?.format
    fun remember(key: String, format: LiveStreamFormatHint) = submit(key, format, false)
    fun invalidate(key: String, format: LiveStreamFormatHint) = submit(key, format, true)
    fun claimSwitch(key: String, now: Long) = cooldown.claim(key, now)
    private fun submit(key: String, format: LiveStreamFormatHint, remove: Boolean): Boolean =
        LiveFormatMemoryCodec.validKey(key) && format.isSwitchable() && queue.trySend(Update(key, format, remove)).isSuccess
    private fun read(): Map<String, LiveFormatPreference> = try {
        atomic.openRead().use {
            require(it.channel.size() <= LiveFormatMemoryCodec.MAX_BYTES)
            LiveFormatMemoryCodec.read(it)
        }
    } catch (_: IOException) { emptyMap() }
      catch (_: RuntimeException) { emptyMap() }
    private fun write(values: Map<String, LiveFormatPreference>) {
        try {
            val output = atomic.startWrite()
            var committed = false
            try {
                LiveFormatMemoryCodec.write(output, values)
                atomic.finishWrite(output); committed = true
            } finally { if (!committed) atomic.failWrite(output) }
        } catch (_: IOException) { /* In-memory preference remains available. */ }
          catch (_: RuntimeException) { /* Fail closed for disk persistence. */ }
    }
    companion object {
        private var instance: DeviceLiveFormatMemory? = null
        @Synchronized fun forApp(context: Context): DeviceLiveFormatMemory =
            instance ?: DeviceLiveFormatMemory(context.applicationContext).also { instance = it }
    }
}