package mnstudio.apps.mnstreamx.data.caption.direct

import android.app.ActivityManager
import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import mnstudio.apps.mnstreamx.domain.caption.CaptionDeadlineException
import mnstudio.apps.mnstreamx.domain.caption.CaptionDiagnosticJournal
import mnstudio.apps.mnstreamx.domain.caption.CaptionMemoryException
import mnstudio.apps.mnstreamx.domain.caption.CaptionResourceCheck
import mnstudio.apps.mnstreamx.domain.caption.CaptionResourcePolicy
import mnstudio.apps.mnstreamx.domain.model.CaptionStage
import mnstudio.apps.mnstreamx.domain.model.CaptionStatus
import mnstudio.apps.mnstreamx.domain.repository.CaptionTranslator
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Used exclusively by the isolated Polish caption service, under its model-tree lock. */
internal class DirectLiveTranslator(context: Context, private val fallback: CaptionTranslator) : CaptionTranslator {
    private val folder = context.noBackupFilesDir.resolve("direct-lab/phase5-model")
    private val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    private val cancelled = AtomicBoolean(false)
    private var verified = false
    private var direct = false
    override val requiresSerialHandoff: Boolean get() = direct
    override val supportsWindowBatching: Boolean get() = direct

    override suspend fun prepare(target: String, progress: (Int) -> Unit) = prepareRoute("en", target, progress)

    override suspend fun download(target: String, progress: (Int) -> Unit) = fallback.download(target, progress)

    override suspend fun prepareRoute(source: String, target: String, progress: (Int) -> Unit) {
        currentCoroutineContext().ensureActive()
        if (cancelled.get()) throw CancellationException("Caption stopped")
        direct = DirectLivePolicy.select(source, target, folder.exists())
        if (!direct) {
            fallback.prepareRoute(source, target, progress)
            return
        }
        fallback.releaseWorkingMemory()
        if (!verified) {
            progress(0)
            DirectLabBundle.verify(folder)
            verified = true
        }
        currentCoroutineContext().ensureActive()
        CaptionDiagnosticJournal.record("DIRECT_ROUTE", 0, "route=pl-ar")
        progress(100)
    }

    private data class Memory(val info: ActivityManager.MemoryInfo, val rss: Long)
    private fun memory(): Memory {
        val info = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        val rss = checkNotNull(DirectLabPolicy.memoryKb(File("/proc/self/status").readText(), "VmRSS"))
        return Memory(info, rss)
    }

    private fun guard(memory: Memory, extraMiB: Long) {
        val info = memory.info
        if (memory.rss <= DirectLivePolicy.RSS_LIMIT_KIB &&
            DirectLabPolicy.admitted(info.availMem, info.threshold, info.lowMemory, extraMiB)) return
        CaptionDiagnosticJournal.record("DIRECT_MEMORY", 0,
            "rss_mb=${memory.rss / 1024},available_mb=${info.availMem / DirectLabPolicy.MIB}")
        val required = maxOf(96 * DirectLabPolicy.MIB, info.threshold.coerceAtLeast(0)) + extraMiB * DirectLabPolicy.MIB
        throw CaptionMemoryException(CaptionResourceCheck(false,
            if (info.lowMemory) CaptionStatus.MEMORY_PRESSURE else CaptionStatus.LOW_MEMORY,
            info.availMem / DirectLabPolicy.MIB, CaptionResourcePolicy.ceilingMb(required),
            CaptionStage.TRANSLATION, CaptionResourcePolicy.ceilingMb(info.threshold.coerceAtLeast(0)), info.lowMemory))
    }

    override suspend fun translate(text: String): String = translateBatch(listOf(text)).single()

    override suspend fun translateBatch(texts: List<String>): List<String> {
        require(texts.size in 1..3)
        if (!direct) return texts.map { fallback.translate(it) }
        val coroutine = currentCoroutineContext()
        val started = SystemClock.elapsedRealtime()
        var previous = ""
        var sampled = Long.MIN_VALUE
        fun checkpoint(stage: String, extra: Long) {
            coroutine.ensureActive()
            if (cancelled.get()) throw CancellationException("Caption stopped")
            val now = SystemClock.elapsedRealtime()
            val elapsed = now - started
            if (elapsed >= DirectLivePolicy.DEADLINE_MS) {
                CaptionDiagnosticJournal.record("DIRECT_DEADLINE", elapsed, "reason=budget")
                throw CaptionDeadlineException(CaptionStage.TRANSLATION, elapsed, DirectLivePolicy.DEADLINE_MS)
            }
            if (stage != previous || sampled == Long.MIN_VALUE || now - sampled >= 250) {
                previous = stage; sampled = now
                guard(memory(), extra)
            }
        }
        val chunks = texts.flatMapIndexed { index, text ->
            // Reject only the malformed utterance, not the whole live session.
            val parts = try { DirectLivePolicy.chunks(text) }
            catch (_: IllegalArgumentException) {
                CaptionDiagnosticJournal.record("DIRECT_REJECT", 0, "reason=input_limit")
                emptyList()
            }
            parts.map { index to it }
        }
        if (chunks.isEmpty()) return List(texts.size) { "" }
        checkpoint("admission", 256)
        checkpoint("tokenizer", 64)
        val results = List(texts.size) { ArrayList<String>() }
        val tokenizerStarted = SystemClock.elapsedRealtime()
        DirectLabEngine(folder, ::checkpoint).use { engine ->
            CaptionDiagnosticJournal.record("DIRECT_TOKENIZER", SystemClock.elapsedRealtime() - tokenizerStarted, "stage=OPEN")
            var offset = 0
            while (offset < chunks.size) {
                checkpoint("group-start", 0)
                val available = memory()
                val size = DirectLivePolicy.groupSize(chunks.size - offset, available.info.availMem, available.rss)
                val batch = chunks.subList(offset, offset + size).map { it.second }
                val output = arrayOfNulls<String>(size)
                val begin = SystemClock.elapsedRealtime()
                engine.translate(batch, onRejected = { index, reason ->
                    check(index in output.indices && output[index] == null)
                    output[index] = ""
                    CaptionDiagnosticJournal.record("DIRECT_REJECT", 0, "reason=$reason")
                }) { index, value, _ ->
                    check(index in output.indices && output[index] == null)
                    output[index] = value
                }
                checkpoint("group-done", 0)
                output.forEachIndexed { index, value ->
                    results[chunks[offset + index].first].add(checkNotNull(value))
                }
                offset += size
                CaptionDiagnosticJournal.record("DIRECT_BATCH", SystemClock.elapsedRealtime() - begin, "size=$size")
            }
        }
        checkpoint("finished", 0)
        return results.map { parts ->
            // Do not cache a partially rejected utterance as a complete translation.
            val translated = if (parts.any { it.isBlank() }) "" else parts.joinToString(" ")
            if (translated.length > 2000) {
                CaptionDiagnosticJournal.record("DIRECT_REJECT", 0, "reason=output_limit")
                ""
            } else translated
        }
    }

    override fun releaseWorkingMemory() = fallback.releaseWorkingMemory()
    override fun cancel() { cancelled.set(true); fallback.cancel() }
    override fun close() { cancel(); fallback.close() }
}