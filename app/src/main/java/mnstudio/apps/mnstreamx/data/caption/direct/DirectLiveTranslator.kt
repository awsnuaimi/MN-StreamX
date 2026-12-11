package mnstudio.apps.mnstreamx.data.caption.direct

import android.app.ActivityManager
import android.content.Context
import android.os.SystemClock
import android.os.Build
import android.os.PowerManager
import mnstudio.apps.mnstreamx.BuildConfig
import mnstudio.apps.mnstreamx.data.caption.root.SerialSharedQualification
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
    private val sharedRoot = context.noBackupFilesDir.resolve("root-caption-lab")
    private val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val nativeThreads = DirectNativeThreadController()
    private var twoQualified = false
    private var t1Groups = 0L
    private var t2Groups = 0L
    private val threadCompleted = LongArray(2)
    private val threadMillis = LongArray(2)
    private var threadReason = DirectNativeThreadController.Reason.UNQUALIFIED
    private var sharedChecked = false
    private var sharedFolder: File? = null
    private var sharedGroups = 0L
    private var originalGroups = 0L
    private var sharedFallbacks = 0L
    private var sharedVerifyMs = 0L
    private var sharedReason = "UNCHECKED"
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
        if (!sharedChecked) {
            // Called under the service model-tree lock, before live speech opens.
            // A stale/invalid report or store keeps the original route available.
            val coroutine = currentCoroutineContext()
            val begin = SystemClock.elapsedRealtime()
            fun active() {
                coroutine.ensureActive()
                if (cancelled.get()) throw CancellationException("Caption stopped")
            }
            sharedFolder = try {
                active()
                val info = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
                if (info.lowMemory || info.availMem <= maxOf(info.threshold, 96 * DirectLabPolicy.MIB)) {
                    sharedReason = "MEMORY"; null
                } else {
                    SerialSharedQualification.validate(sharedRoot, BuildConfig.VERSION_CODE.toLong(), ::active)
                        .also { sharedReason = "QUALIFIED" }
                }
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { sharedReason = "UNQUALIFIED"; null }
            active()
            if (sharedFolder != null) {
                twoQualified = try {
                    SerialSharedQualification.qualifyTwo(sharedRoot, BuildConfig.VERSION_CODE.toLong(), ::active)
                } catch (error: CancellationException) { throw error }
                catch (_: Exception) { false }
            }
            active()
            threadReason = when {
                sharedFolder == null -> DirectNativeThreadController.Reason.ORIGINAL
                twoQualified -> DirectNativeThreadController.Reason.WARMUP
                else -> DirectNativeThreadController.Reason.UNQUALIFIED
            }
            sharedChecked = true
            sharedVerifyMs = SystemClock.elapsedRealtime() - begin
        }
        CaptionDiagnosticJournal.record("DIRECT_SHARED_ROUTE", sharedVerifyMs, "reason=$sharedReason")
        recordSharedTotals()
        CaptionDiagnosticJournal.record("DIRECT_ROUTE", 0, "route=pl-ar")
        progress(100)
    }

    private fun recordSharedTotals() {
        CaptionDiagnosticJournal.record("DIRECT_THREADS_TOTAL", 0,
            "qualified=$twoQualified,t1=${t1Groups.coerceAtMost(999999999)},t2=${t2Groups.coerceAtMost(999999999)},reason=${threadReason.name}")
        CaptionDiagnosticJournal.record("DIRECT_THREAD_TIMING_TOTAL", 0,
            "t1_ok=${threadCompleted[0]},t1_ms=${threadMillis[0]},t2_ok=${threadCompleted[1]},t2_ms=${threadMillis[1]}")
        CaptionDiagnosticJournal.record("DIRECT_SHARED_TOTAL", 0,
            "mode=${if (sharedFolder != null) "SHARED" else "ORIGINAL"},shared=${sharedGroups.coerceAtMost(999999999)},original=${originalGroups.coerceAtMost(999999999)},fallback=${sharedFallbacks.coerceAtMost(999999999)},verify_ms=${sharedVerifyMs.coerceIn(0, 999999999999L)}")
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
            val vocabulary = workProfile.measure(DirectWorkProfile.Scope.MT_ENGINE_SETUP) {
                vocabularyCache.acquire(build = {
                    workProfile.measure(DirectWorkProfile.Scope.MT_VOCAB_BUILD) {
                        DirectVocabularyReader.read(folder) { checkpoint("vocabulary", 0) }
                    }
                }, onReuse = { workProfile.measure(DirectWorkProfile.Scope.MT_VOCAB_REUSE) { checkCall() } })
            }
            val thermal = if (Build.VERSION.SDK_INT >= 29) runCatching { power?.currentThermalStatus }.getOrNull() else null
            checkCall()
            val resource = memory()
            checkCall()
            val decision = nativeThreads.select(sharedFolder != null, twoQualified,
                Runtime.getRuntime().availableProcessors(), thermal, resource.availableBytes,
                resource.thresholdBytes, resource.rssKiB, resource.low)
            threadReason = decision.reason
            var engineThreads = decision.threads
            fun newEngine(): DirectLabEngine = workProfile.measure(DirectWorkProfile.Scope.MT_ENGINE_SETUP) {
                DirectLabEngine(folder, null, vocabulary, workProfile, sharedFolder ?: folder,
                    intraOpThreads = engineThreads, checkpoint = ::checkpoint)
            }
            var engine: DirectLabEngine? = newEngine()
            try {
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
                    fun translate(input: List<String>, map: (Int) -> Int) {
                        if (sharedFolder != null) sharedGroups++ else originalGroups++
                        if (engineThreads == 2) t2Groups++ else t1Groups++
                        val began = SystemClock.elapsedRealtime()
                        checkNotNull(engine).translate(input, onRejected = { index, reason ->
                            CaptionDiagnosticJournal.record("DIRECT_REJECT", 0, "reason=$reason")
                            accept(map(index), "")
                        }) { index, value, _ -> accept(map(index), value) }
                        // Count only completed translate() calls here; attempts (including
                        // failures) are recorded separately. Excludes tokenizer setup.
                        val slot = engineThreads - 1
                        threadCompleted[slot] = (threadCompleted[slot] + 1).coerceAtMost(999999999L)
                        threadMillis[slot] = (threadMillis[slot] +
                            (SystemClock.elapsedRealtime() - began).coerceIn(0L, 600000L)).coerceAtMost(999999999999L)
                    }
                    try { translate(batch) { it } }
                    catch (error: DirectSharedGraphFailure) {
                        if (sharedFolder == null) throw error
                        // Disable shared for this translator even if cleanup or budget vetoes retry.
                        sharedFolder = null
                        engineThreads = 1
                        nativeThreads.backoff()
                        threadReason = DirectNativeThreadController.Reason.ORIGINAL
                        sharedFallbacks++
                        sharedReason = "NATIVE_FAILURE"
                        CaptionDiagnosticJournal.record("DIRECT_SHARED_ROUTE", 0, "reason=$sharedReason")
                        if (!DirectSharedRetry.allowed(error)) throw error
                        val old = engine; engine = null
                        old?.close() // All graph/state owners have already unwound.
                        // No fresh deadline, no replay of any accepted/rejected chunk.
                        // Retry only unresolved inputs, individually, under the original limits.
                        val pending = DirectSharedRetry.pending(seen)
                        if (pending.isNotEmpty()) {
                            checkCall()
                            val reclaimStarted = SystemClock.elapsedRealtime()
                            val probe = serialMemory.check("admission", 192)
                            recordReclaim(probe, SystemClock.elapsedRealtime() - reclaimStarted)
                            guard(probe)
                            checkpoint("tokenizer", 64)
                            engine = newEngine()
                            for (index in pending) translate(listOf(batch[index])) { index }
                        } else {
                            checkCall()
                            checkpoint("tokenizer", 64)
                            engine = newEngine()
                        }
                    }
                    check(seen.all { it }) { "Incomplete direct group" }
                    checkpoint("group-done", 0)
                    offset += size
                    CaptionDiagnosticJournal.record("DIRECT_BATCH", SystemClock.elapsedRealtime() - begin, "size=$size")
                }
            } finally { engine?.close() }
            checkpoint("finished", 0)
            check(results.complete) { "Incomplete direct utterance" }
        } catch (error: CaptionDeadlineException) {
            nativeThreads.backoff()
            throw error
        } catch (error: CaptionMemoryException) {
            nativeThreads.backoff()
            vocabularyCache.clear()
            throw error
        } finally {
            // All serial engine/session/result/codec owners have unwound before
            // purging unused allocator pages. Cleanup must not mask a primary failure.
            runCatching { trimNative() }
            // Publish even for a deadline or partial result; no source text or tokens.
            runCatching { DirectLiveWorkTotals.record(workProfile) }
            runCatching { recordSharedTotals() }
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
