package mnstudio.apps.mnstreamx.data.diagnostics

import android.content.Context
import android.util.AtomicFile
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import mnstudio.apps.mnstreamx.domain.performance.StabilityEvidence
import mnstudio.apps.mnstreamx.domain.performance.StabilityIdentity
import mnstudio.apps.mnstreamx.domain.performance.StabilityLedger
import mnstudio.apps.mnstreamx.domain.performance.StabilityLedgerCodec
import mnstudio.apps.mnstreamx.domain.performance.StabilityLedgerState
import mnstudio.apps.mnstreamx.domain.performance.StabilityMemoryResult
import mnstudio.apps.mnstreamx.domain.performance.StabilityMemorySink
import mnstudio.apps.mnstreamx.domain.performance.StabilityMemoryStatus

/** One bounded writer for the application; no disk reads or writes on the player thread. */
internal class DeviceStabilityMemory private constructor(context: Context) : StabilityMemorySink {
    private val atomic by lazy { AtomicFile(context.noBackupFilesDir.resolve("live_stability_s2.bin")) }
    private data class Update(val key: StabilityIdentity, val evidence: StabilityEvidence,
        val complete: (StabilityMemoryResult) -> Unit)
    @Volatile private var published: StabilityLedgerState? = null
    private val queue = Channel<Update>(64)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    init {
        scope.launch {
            val ledger = StabilityLedger(read())
            published = ledger.state()
            for (update in queue) {
                val result = ledger.update(update.key, update.evidence, System.currentTimeMillis())
                val state = ledger.state()
                published = state
                val status = when {
                    !update.evidence.useful -> StabilityMemoryStatus.SKIPPED
                    write(state) -> StabilityMemoryStatus.SAVED
                    else -> StabilityMemoryStatus.MEMORY_ONLY
                }
                update.complete(result.copy(status = status))
            }
        }
    }
    override fun submit(key: StabilityIdentity, evidence: StabilityEvidence,
        complete: (StabilityMemoryResult) -> Unit): Boolean = queue.trySend(Update(key, evidence, complete)).isSuccess

    fun lookup(key: StabilityIdentity): StabilityMemoryResult? = published?.let {
        StabilityLedger.recommendation(it, key, System.currentTimeMillis())
    }

    private fun read(): StabilityLedgerState = try {
        atomic.openRead().use {
            require(it.channel.size() <= StabilityLedgerCodec.MAX_BYTES)
            StabilityLedgerCodec.read(it)
        }
    } catch (_: IOException) { StabilityLedgerState() }
      catch (_: IllegalArgumentException) { StabilityLedgerState() }
      catch (_: SecurityException) { StabilityLedgerState() }

    private fun write(state: StabilityLedgerState): Boolean = try {
        val output = atomic.startWrite()
        var committed = false
        try {
            StabilityLedgerCodec.write(output, state)
            atomic.finishWrite(output)
            committed = true
        } finally { if (!committed) atomic.failWrite(output) }
        true
    } catch (_: IOException) { false }
      catch (_: IllegalArgumentException) { false }
      catch (_: SecurityException) { false }

    companion object {
        private var instance: DeviceStabilityMemory? = null
        @Synchronized fun forApp(context: Context): DeviceStabilityMemory =
            instance ?: DeviceStabilityMemory(context.applicationContext).also { instance = it }
    }
}