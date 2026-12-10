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
import mnstudio.apps.mnstreamx.domain.repository.ProgressiveCaptionTranslator
import mnstudio.apps.mnstreamx.data.caption.NativeWhisper
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Used exclusively by the isolated Polish caption service, under its model-tree lock. */
internal class DirectLiveTranslator(context: Context, private val fallback: CaptionTranslator) : CaptionTranslator, ProgressiveCaptionTranslator {
    private val folder = context.noBackupFilesDir.resolve("direct-lab/phase5-model")
    private val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    private val cancelled = AtomicBoolean(false)
    private var verified = false
    private var direct = false
    private val workProfile = DirectWorkProfile()
    private val vocabularyCache = DirectVocabularyCache()
    override val requiresSerialHandoff: Boolean get() = direct
    override val supportsWindowBatching: Boolean get() = direct

    override suspend fun prepare(target: String, progress: (Int) -> Unit) = prepareRoute("en", target, progress)

    override suspend fun download(target: String, progress: (Int) -> Unit) = fallback.download(target, progress)

    override suspend fun prepareRoute(source: String, target: String, progress: (Int) -> Unit) {
        currentCoroutineContext().ensureActive()
        if (cancelled.get()) throw CancellationException("Caption stopped")
        direct = DirectLivePolicy.select(source, target, folder.exists())
        if (!direct) {
            vocabularyCache.clear()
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

    private fun memory(): DirectSerialMemoryGate.Sample {
        val info = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        val rss = checkNotNull(DirectLabPolicy.memoryKb(File("/proc/self/status").readText(), "VmRSS"))
        return DirectSerialMemoryGate.Sample(rss, info.availMem, info.threshold, info.lowMemory)
    }

    private fun trimNative(): Boolean = try {
        NativeWhisper().trimMemory(); true
    } catch (_: LinkageError) { false }

    private fun recordReclaim(probe: DirectSerialMemoryGate.Probe, elapsed: Long) {
        val memory = probe.after
        if (probe.trimAttempted) {
            CaptionDiagnosticJournal.record("DIRECT_RECLAIM_PHASE", elapsed,
                "stage=${probe.stage.name},ok=${probe.trimCompleted}")
            CaptionDiagnosticJournal.record("DIRECT_RECLAIM_FREE", 0,
                "before_mb=${probe.before.availableBytes / DirectLabPolicy.MIB},after_mb=${memory.availableBytes / DirectLabPolicy.MIB}")
            CaptionDiagnosticJournal.record("DIRECT_RECLAIM_RSS", 0,
                "before_mb=${probe.before.rssKiB / 1024},after_mb=${memory.rssKiB / 1024}")
        }
    }

    private fun guard(probe: DirectSerialMemoryGate.Probe) {
        val memory = probe.after
        val reason = probe.reason ?: return
        CaptionDiagnosticJournal.record("DIRECT_MEMORY_PHASE", 0,
            "stage=${probe.stage.name},extra_mb=${probe.extraMiB},reason=${reason.name}")
        CaptionDiagnosticJournal.record("DIRECT_MEMORY", 0,
            "rss_mb=${memory.rssKiB / 1024},available_mb=${memory.availableBytes / DirectLabPolicy.MIB}")
        throw CaptionMemoryException(CaptionResourceCheck(false,
            if (memory.low) CaptionStatus.MEMORY_PRESSURE else CaptionStatus.LOW_MEMORY,
            memory.availableBytes / DirectLabPolicy.MIB,
            if (probe.hasFreeRamBudget) CaptionResourcePolicy.ceilingMb(probe.requiredBytes) else null,
            CaptionStage.TRANSLATION, CaptionResourcePolicy.ceilingMb(memory.thresholdBytes.coerceAtLeast(0)), memory.low))
    }

    override suspend fun translate(text: String): String = translateBatch(listOf(text)).single()

    override suspend fun translateBatch(texts: List<String>): List<String> {
        require(texts.size in 1..3)
        val output = arrayOfNulls<String>(texts.size)
        translateProgressively(texts) { index, value -> output[index] = value }
        return output.map { checkNotNull(it) }
    }

    override suspend fun translateProgressively(texts: List<String>, delivered: (Int, String) -> Unit) {
        require(texts.size in 1..3)
        if (!direct) {
            texts.forEachIndexed { index, text ->
                currentCoroutineContext().ensureActive()
                if (cancelled.get()) throw CancellationException("Caption stopped")
                val value = fallback.translate(text)
                currentCoroutineContext().ensureActive()
                if (cancelled.get()) throw CancellationException("Caption stopped")
                delivered(index, value)
            }
            return
        }
        val coroutine = currentCoroutineContext()
        val started = SystemClock.elapsedRealtime()
        var previous = ""
        var sampled = Long.MIN_VALUE
        fun checkCall() {
            coroutine.ensureActive()
            if (cancelled.get()) throw CancellationException("Caption stopped")
            val elapsed = SystemClock.elapsedRealtime() - started
            if (elapsed >= DirectLivePolicy.DEADLINE_MS) {
                CaptionDiagnosticJournal.record("DIRECT_DEADLINE", elapsed, "reason=budget")
                throw CaptionDeadlineException(CaptionStage.TRANSLATION, elapsed, DirectLivePolicy.DEADLINE_MS)
            }
        }
        val serialMemory = DirectSerialMemoryGate(::memory, ::trimNative, ::checkCall)
        fun checkpoint(stage: String, extra: Long) {
            checkCall()
            val now = SystemClock.elapsedRealtime()
            if (stage != previous || sampled == Long.MIN_VALUE || now - sampled >= 250) {
                previous = stage; sampled = now
                val probe = workProfile.measure(DirectWorkProfile.Scope.MT_CHECK) { serialMemory.check(stage, extra) }
                recordReclaim(probe, SystemClock.elapsedRealtime() - now)
                guard(probe)
            }
        }
        try {
            val partsByInput = texts.map { text ->
                // Reject only the malformed utterance, not the whole live session.
                try { DirectLivePolicy.chunks(text) }
                catch (_: IllegalArgumentException) {
                    CaptionDiagnosticJournal.record("DIRECT_REJECT", 0, "reason=input_limit")
                    emptyList()
                }
            }
            val chunks = partsByInput.flatten()
            val results = DirectUtteranceDelivery(partsByInput.map { it.size }) { index, value ->
                // A finished utterance is valuable even if the next checkpoint
                // reaches the batch deadline. Cancellation still vetoes delivery.
                coroutine.ensureActive()
                if (cancelled.get()) throw CancellationException("Caption stopped")
                if (value.length > 2000) {
                    CaptionDiagnosticJournal.record("DIRECT_REJECT", 0, "reason=output_limit")
                    delivered(index, "")
                } else delivered(index, value)
            }
            results.deliverEmptyInputs()
            if (chunks.isEmpty()) return
            val admissionStarted = SystemClock.elapsedRealtime()
            val admission = serialMemory.admit(onInitial = { probe ->
                recordReclaim(probe, SystemClock.elapsedRealtime() - admissionStarted)
            })
            CaptionDiagnosticJournal.record("DIRECT_ADMISSION", SystemClock.elapsedRealtime() - admissionStarted,
                "mode=${admission.mode.name},polls=${admission.polls},free_mb=${admission.final.after.availableBytes / DirectLabPolicy.MIB},required_mb=${CaptionResourcePolicy.ceilingMb(admission.final.requiredBytes)}")
            guard(admission.final)
            checkCall()
            val singleOnly = admission.mode == DirectSerialMemoryGate.AdmissionMode.SINGLE
            checkpoint("tokenizer", 64)
            val tokenizerStarted = SystemClock.elapsedRealtime()
            workProfile.measure(DirectWorkProfile.Scope.MT_ENGINE_SETUP) {
                val vocabulary = vocabularyCache.acquire(build = {
                    workProfile.measure(DirectWorkProfile.Scope.MT_VOCAB_BUILD) {
                        DirectVocabularyReader.read(folder) { checkpoint("vocabulary", 0) }
                    }
                }, onReuse = { workProfile.measure(DirectWorkProfile.Scope.MT_VOCAB_REUSE) { checkCall() } })
                DirectLabEngine(folder, vocabulary, workProfile, ::checkpoint)
            }.use { engine ->
                CaptionDiagnosticJournal.record("DIRECT_TOKENIZER", SystemClock.elapsedRealtime() - tokenizerStarted, "stage=OPEN")
                var offset = 0
                while (offset < chunks.size) {
                    checkpoint("group-start", 0)
                    val available = memory()
                    val size = if (singleOnly) 1 else DirectLivePolicy.groupSize(chunks.size - offset, available.availableBytes, available.rssKiB)
                    val batch = chunks.subList(offset, offset + size)
                    val seen = BooleanArray(size)
                    fun accept(index: Int, value: String) {
                        check(index in seen.indices && !seen[index])
                        seen[index] = true
                        results.accept(offset + index, value)
                    }
                    val begin = SystemClock.elapsedRealtime()
                    engine.translate(batch, onRejected = { index, reason ->
                        CaptionDiagnosticJournal.record("DIRECT_REJECT", 0, "reason=$reason")
                        accept(index, "")
                    }) { index, value, _ -> accept(index, value) }
                    check(seen.all { it }) { "Incomplete direct group" }
                    checkpoint("group-done", 0)
                    offset += size
                    CaptionDiagnosticJournal.record("DIRECT_BATCH", SystemClock.elapsedRealtime() - begin, "size=$size")
                }
            }
            checkpoint("finished", 0)
            check(results.complete) { "Incomplete direct utterance" }
        } catch (error: CaptionMemoryException) {
            vocabularyCache.clear()
            throw error
        } finally {
            // All serial engine/session/result/codec owners have unwound before
            // purging unused allocator pages. Cleanup must not mask a primary failure.
            runCatching { trimNative() }
            // Publish even for a deadline or partial result; no source text or tokens.
            runCatching { DirectLiveWorkTotals.record(workProfile) }
        }
    }

    override fun releaseWorkingMemory() {
        try { fallback.releaseWorkingMemory() } finally {
            if (vocabularyCache.hasValue()) {
                val retain = runCatching {
                    val info = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
                    DirectVocabularyCache.retain(info.availMem, info.threshold, info.lowMemory)
                }.getOrDefault(false)
                if (!retain) vocabularyCache.clear()
            }
        }
    }
    override fun cancel() { cancelled.set(true); fallback.cancel() }
    override fun close() { try { cancel() } finally { vocabularyCache.clear(); fallback.close() } }
}
