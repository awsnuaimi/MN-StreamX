package mnstudio.apps.mnstreamx.data.diagnostics

import android.content.Context
import android.util.AtomicFile
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import mnstudio.apps.mnstreamx.domain.performance.*

/** One bounded IO worker; no player-thread disk access. Permission is never persisted here. */
internal class DeviceLiveFormatMemory private constructor(context: Context) {
    private val atomic by lazy { AtomicFile(context.noBackupFilesDir.resolve("live_format_s5.bin")) }
    private val history by lazy { AtomicFile(context.noBackupFilesDir.resolve("live_format_audit_s51.bin")) }
    private sealed interface Command
    private data class Update(val key: String, val format: LiveStreamFormatHint, val remove: Boolean) : Command
    private data class Audit(val event: FormatAuditEvent) : Command
    private val queue = Channel<Command>(64)
    private val cooldown = LiveFormatCooldown()
    @Volatile private var published: Map<String, LiveFormatPreference> = emptyMap()
    @Volatile private var auditEvents: List<FormatAuditEvent> = emptyList()
    @Volatile private var memoryRead = FormatDiskState.LOADING
    @Volatile private var historyRead = FormatDiskState.LOADING
    @Volatile private var historyWrite: FormatDiskState? = null
    private val hits = AtomicLong(); private val misses = AtomicLong(); private val expired = AtomicLong()
    private val loading = AtomicLong(); private val memoryRejected = AtomicLong(); private val historyRejected = AtomicLong()
    init {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            val loaded = readMemory()
            val values = loaded.first.toMutableMap()
            published = values.toMap(); memoryRead = loaded.second
            val savedHistory = readHistory()
            auditEvents = savedHistory.first; historyRead = savedHistory.second
            for (command in queue) {
                when (command) {
                    is Audit -> append(command.event)
                    is Update -> {
                        val now = System.currentTimeMillis()
                        values.entries.removeAll { !LiveFormatMemoryCodec.fresh(it.value, now) }
                        if (command.remove) {
                            if (values[command.key]?.format == command.format) values.remove(command.key)
                        } else if (now > 0) values[command.key] = LiveFormatPreference(command.format, now)
                        while (values.size > LiveFormatMemoryCodec.LIMIT) {
                            val oldest = values.minByOrNull { it.value.at } ?: break
                            values.remove(oldest.key)
                        }
                        val snapshot = values.toMap()
                        published = snapshot
                        val written = writeAtomic(atomic) { LiveFormatMemoryCodec.write(it, snapshot) }
                        val verified = written && readMemory().let { it.second == FormatDiskState.LOADED && it.first == snapshot }
                        append(FormatAuditEvent(now.coerceAtLeast(1L),
                            if (command.remove) FormatAuditKind.MEMORY_INVALIDATE else FormatAuditKind.MEMORY_WRITE,
                            command.format, command.format, disk = if (verified) FormatDiskState.VERIFIED else FormatDiskState.FAILED))
                    }
                }
            }
        }
    }
    fun lookup(key: String): LiveStreamFormatHint? {
        if (memoryRead == FormatDiskState.LOADING) { loading.incrementAndGet(); return null }
        val value = published[key]
        if (value == null) { misses.incrementAndGet(); return null }
        if (!LiveFormatMemoryCodec.fresh(value, System.currentTimeMillis())) { expired.incrementAndGet(); return null }
        hits.incrementAndGet(); return value.format
    }
    fun snapshot() = FormatAuditSnapshot(auditEvents, memoryRead, historyRead, historyWrite,
        hits.get(), misses.get(), expired.get(), loading.get(), memoryRejected.get(), historyRejected.get())
    fun record(event: FormatAuditEvent) {
        if (queue.trySend(Audit(event)).isFailure) historyRejected.incrementAndGet()
    }
    fun remember(key: String, format: LiveStreamFormatHint) = submit(key, format, false)
    fun invalidate(key: String, format: LiveStreamFormatHint) = submit(key, format, true)
    fun claimSwitch(key: String, now: Long) = cooldown.claim(key, now)
    private fun submit(key: String, format: LiveStreamFormatHint, remove: Boolean): Boolean {
        val accepted = LiveFormatMemoryCodec.validKey(key) && format.isSwitchable() &&
            queue.trySend(Update(key, format, remove)).isSuccess
        if (!accepted) memoryRejected.incrementAndGet()
        return accepted
    }
    private fun append(event: FormatAuditEvent) {
        val next = FormatAuditCodec.append(auditEvents, event)
        val written = writeAtomic(history) { FormatAuditCodec.write(it, next) }
        val verified = written && readHistory().let { it.second == FormatDiskState.LOADED && it.first == next }
        auditEvents = next
        historyWrite = if (verified) FormatDiskState.VERIFIED else FormatDiskState.FAILED
    }
    private fun readMemory(): Pair<Map<String, LiveFormatPreference>, FormatDiskState> = try {
        atomic.openRead().use {
            require(it.channel.size() <= LiveFormatMemoryCodec.MAX_BYTES)
            LiveFormatMemoryCodec.read(it) to FormatDiskState.LOADED
        }
    } catch (_: FileNotFoundException) { emptyMap<String, LiveFormatPreference>() to FormatDiskState.MISSING }
      catch (_: IOException) { emptyMap<String, LiveFormatPreference>() to FormatDiskState.FAILED }
      catch (_: RuntimeException) { emptyMap<String, LiveFormatPreference>() to FormatDiskState.FAILED }
    private fun readHistory(): Pair<List<FormatAuditEvent>, FormatDiskState> = try {
        history.openRead().use {
            require(it.channel.size() <= FormatAuditCodec.MAX_BYTES)
            FormatAuditCodec.read(it) to FormatDiskState.LOADED
        }
    } catch (_: FileNotFoundException) { emptyList<FormatAuditEvent>() to FormatDiskState.MISSING }
      catch (_: IOException) { emptyList<FormatAuditEvent>() to FormatDiskState.FAILED }
      catch (_: RuntimeException) { emptyList<FormatAuditEvent>() to FormatDiskState.FAILED }
    private fun writeAtomic(file: AtomicFile, encode: (java.io.OutputStream) -> Unit): Boolean = try {
        val output = file.startWrite()
        var committed = false
        try {
            encode(output)
            file.finishWrite(output); committed = true
        } finally { if (!committed) file.failWrite(output) }
        committed
    } catch (_: IOException) { false }
      catch (_: RuntimeException) { false }
    companion object {
        private var instance: DeviceLiveFormatMemory? = null
        @Synchronized fun forApp(context: Context): DeviceLiveFormatMemory =
            instance ?: DeviceLiveFormatMemory(context.applicationContext).also { instance = it }
    }
}