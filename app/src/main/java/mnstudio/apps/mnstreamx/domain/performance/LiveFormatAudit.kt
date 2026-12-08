package mnstudio.apps.mnstreamx.domain.performance

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream

enum class FormatAuditKind { ERROR, BLOCKED, STARTED, OUTPUT_RESUMED, FAILED, CANCELLED, MEMORY_WRITE, MEMORY_INVALIDATE }
enum class FormatDiskState { LOADING, MISSING, LOADED, VERIFIED, FAILED }

/** No account/channel/URL/key fields. STARTED and its outcome share the start time, not an identity. */
data class FormatAuditEvent(
    val atMs: Long,
    val kind: FormatAuditKind,
    val from: LiveStreamFormatHint,
    val to: LiveStreamFormatHint,
    val reason: LiveFormatReason? = null,
    val blocker: LiveFormatBlock = LiveFormatBlock.NONE,
    val code: Int = 0,
    val trialAtMs: Long = 0,
    val disk: FormatDiskState? = null,
    val eligibleErrors: Int = 0,
    val pending: LiveFormatReason? = null,
    val httpStatus: Int? = null,
    val retryable: Boolean? = null
)

data class FormatAuditSnapshot(
    val events: List<FormatAuditEvent> = emptyList(),
    val memoryRead: FormatDiskState = FormatDiskState.LOADING,
    val historyRead: FormatDiskState = FormatDiskState.LOADING,
    val historyWrite: FormatDiskState? = null,
    val hits: Long = 0, val misses: Long = 0, val expired: Long = 0, val loading: Long = 0,
    val memoryRejected: Long = 0, val historyRejected: Long = 0
)

internal object FormatAuditCodec {
    const val LIMIT = 32
    const val MAX_BYTES = 16 * 1024L
    private const val MAGIC = 0x4d4e4131
    fun append(old: List<FormatAuditEvent>, event: FormatAuditEvent) = (listOf(event) + old).take(LIMIT)
    fun write(output: OutputStream, events: List<FormatAuditEvent>) {
        require(events.size <= LIMIT)
        val d = DataOutputStream(output)
        d.writeInt(MAGIC); d.writeInt(events.size)
        for (e in events) {
            validate(e)
            d.writeLong(e.atMs); d.writeUTF(e.kind.name); d.writeUTF(e.from.name); d.writeUTF(e.to.name)
            d.writeUTF(e.reason?.name ?: ""); d.writeUTF(e.blocker.name); d.writeInt(e.code)
            d.writeLong(e.trialAtMs); d.writeUTF(e.disk?.name ?: "")
            d.writeInt(e.eligibleErrors); d.writeUTF(e.pending?.name ?: "")
            d.writeInt(e.httpStatus ?: 0); d.writeByte(when (e.retryable) { true -> 1; false -> 2; null -> 0 })
        }
        d.flush()
    }
    fun read(input: InputStream): List<FormatAuditEvent> {
        val d = DataInputStream(input)
        require(d.readInt() == MAGIC)
        val count = d.readInt(); require(count in 0..LIMIT)
        val events = List(count) {
            FormatAuditEvent(d.readLong(), FormatAuditKind.valueOf(d.readUTF()),
                LiveStreamFormatHint.valueOf(d.readUTF()), LiveStreamFormatHint.valueOf(d.readUTF()),
                d.readUTF().takeIf { it.isNotEmpty() }?.let(LiveFormatReason::valueOf),
                LiveFormatBlock.valueOf(d.readUTF()), d.readInt(), d.readLong(),
                d.readUTF().takeIf { it.isNotEmpty() }?.let(FormatDiskState::valueOf), d.readInt(),
                d.readUTF().takeIf { it.isNotEmpty() }?.let(LiveFormatReason::valueOf),
                d.readInt().takeUnless { it == 0 }, when (d.readUnsignedByte()) {
                    0 -> null; 1 -> true; 2 -> false; else -> error("Invalid retryability")
                }).also(::validate)
        }
        require(d.read() == -1)
        return events
    }
    private fun validate(e: FormatAuditEvent) {
        require(e.atMs > 0 && e.trialAtMs >= 0 && e.code in -1_000_000..1_000_000 && e.eligibleErrors in 0..1_000_000)
        require(e.httpStatus == null || e.httpStatus in 100..599)
    }
}

/** Player-thread state only. First actual output is not proof of sustained success. */
internal class LiveFormatAudit(private val now: () -> Long, private val emit: (FormatAuditEvent) -> Unit) {
    private var trial: FormatAuditEvent? = null
    fun start(from: LiveStreamFormatHint, to: LiveStreamFormatHint, reason: LiveFormatReason) {
        cancel()
        if (from == to) return
        val at = now().coerceAtLeast(1L)
        val event = FormatAuditEvent(at, FormatAuditKind.STARTED, from, to, reason, trialAtMs = at)
        trial = event
        emit(event)
    }
    fun progress() = end(FormatAuditKind.OUTPUT_RESUMED)
    fun failed(code: Int, httpStatus: Int? = null) = end(FormatAuditKind.FAILED, code, httpStatus)
    fun cancel() = end(FormatAuditKind.CANCELLED)
    private fun end(kind: FormatAuditKind, code: Int = 0, httpStatus: Int? = null) {
        val start = trial ?: return
        trial = null
        emit(start.copy(atMs = now().coerceAtLeast(1L), kind = kind,
            code = code.coerceIn(-1_000_000, 1_000_000), httpStatus = httpStatus?.takeIf { it in 100..599 }))
    }
    fun error(detail: LiveFormatDetail, cause: LiveFormatReason?, code: Int,
        httpStatus: Int? = null, retryable: Boolean? = null) {
        emit(FormatAuditEvent(now().coerceAtLeast(1L), FormatAuditKind.ERROR, detail.current, detail.current,
            cause, detail.blocker, code.coerceIn(-1_000_000, 1_000_000),
            eligibleErrors = detail.eligibleErrors, pending = detail.pending,
            httpStatus = httpStatus?.takeIf { it in 100..599 }, retryable = retryable))
    }
    fun blocked(before: LiveFormatDetail, after: LiveFormatDetail, blocker: LiveFormatBlock = after.blocker) {
        val pending = before.pending ?: return
        if (after.switches != before.switches) return
        val target = when (before.current) {
            LiveStreamFormatHint.TS -> LiveStreamFormatHint.HLS
            LiveStreamFormatHint.HLS -> LiveStreamFormatHint.TS
            else -> return
        }
        emit(FormatAuditEvent(now().coerceAtLeast(1L), FormatAuditKind.BLOCKED,
            before.current, target, pending, blocker))
    }
}