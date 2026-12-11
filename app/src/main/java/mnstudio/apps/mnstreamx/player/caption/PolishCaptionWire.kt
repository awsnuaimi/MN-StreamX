package mnstudio.apps.mnstreamx.player.caption

import android.os.Bundle
import android.os.Message
import android.os.Messenger
import mnstudio.apps.mnstreamx.domain.caption.CaptionPipelineState
import mnstudio.apps.mnstreamx.domain.caption.CaptionDiagnosticJournal
import mnstudio.apps.mnstreamx.domain.caption.CaptionStopOrigin

internal object PolishCaptionWire {
    const val START = 1
    const val STOP = 2
    const val AUDIO = 3
    const val READY = 4
    const val ACK = 5
    const val STATE = 6
    const val DONE = 7
    const val LIMIT = 8
    const val MEMORY = 9
    const val STOP_ACK = 10
    const val MAX_SAMPLES = 80_000
    private val memoryFormat = Regex("stage=(MODEL|RECOGNIZER|RELEASED),heap_mb=[0-9]+,pss_mb=[0-9]+")
    private var lastMemory = emptyList<String>()
    private var lastPerformance = emptyList<String>()
    private val performancePatterns = mapOf(
        "RESIDENT_ROUTE" to Regex("mode=continuous"),
        "RESIDENT_MEMORY" to Regex("rss_mb=[0-9]{1,6},pss_mb=[0-9]{1,6},hwm_mb=[0-9]{1,6},peak_pss_mb=[0-9]{1,6}"),
        "RESIDENT_GUARD" to Regex("reason=(rss_limit|pss_limit|system_memory|invalid_memory|projected_rss|projected_pss)"),
        "RESIDENT_LAG" to Regex("age_ms=[0-9]{1,6},text_ms=[0-9]{1,6}"),
        "RESIDENT_STOP" to Regex("reason=(memory|lag|failure|audio_wait)"),
        "RESIDENT_AUDIO_WAIT" to Regex("wait_ms=[0-9]{1,6}"),
        "RESIDENT_PCM" to Regex("window_ms=500,tap_capacity=24,service_capacity=32"),
        "RESIDENT_BOUNDARIES" to Regex("count=[0-9]{1,9}"),
        "RESIDENT_DEADLINE" to Regex("kind=(NONE|COMPUTE|MEDIA_AGE|QUEUE_WAIT|UTTERANCE_LENGTH|QUEUE_DEPTH),value=[0-9]{1,12},limit=[0-9]{1,12}"),
        "CAPTION_FAILURE" to Regex("(stage=(SPEECH|TRANSLATION|THROUGHPUT|LAG),type=deadline|type=(timeout|memory|oom|native_link|[A-Za-z][A-Za-z0-9]{0,30}(Exception|Error)))"),
        "DIRECT_REJECT" to Regex("reason=(input_limit|output_limit|no_eos|no_arabic|repetition)"),
        "VOSK_INPUT" to Regex("reason=flat_pcm,audio_ms=[0-9]{1,6}"),
        "DIRECT_CUE_AGE" to Regex("oldest_ms=[0-9]{1,6},queue_ms=[0-9]{1,6}"),
        "DIRECT_FRESH_DROP" to Regex("count=[1-8],audio_ms=[0-9]{1,6}"),
        "DIRECT_SCHEDULE" to Regex("windows=[1-6],audio_ms=[0-9]{1,6},dropped=[0-9]{1,2}"),
        "DIRECT_CUES" to Regex("ready=[0-9]{1,2},stale=[0-9]{1,2},overflow=[0-9]{1,2}"),
        "DIRECT_STREAM" to Regex("windows=[1-6],resets=[1-6],segments=[0-6]"),
        "DIRECT_BOUNDARIES" to Regex("separated=[0-9]{1,3}"),
        "DIRECT_ENDPOINTS" to Regex("ready=[0-6],overflow=[0-9]{1,3}"),
        "DIRECT_LATENCY_POLICY" to Regex("predict_ms=[0-9]{1,6},lag_ms=[0-9]{1,6}"),
        "DIRECT_PREDICT_DROP" to Regex("count=[0-9]{1,2}"),
        "DIRECT_AUDIO_DROP" to Regex("count=[0-9]{1,9}"),
        "DIRECT_SPEECH_BUDGET" to Regex("kept=[0-6],dropped=[1-6]"),
        "DIRECT_TEXT_BUDGET" to Regex("kept=[0-6],dropped=[1-6]"),
        "DIRECT_GROUP_POLICY" to Regex("target=[346],predict_ms=[0-9]{1,6}"),
        "VOSK_PROFILE" to Regex("stage=(LOAD|RECOGNIZER|CLOSE_RECOGNIZER|CLOSE_MODEL|TRIM)"),
        "DIRECT_TOKENIZER" to Regex("stage=OPEN"),
        "DIRECT_ROUTE" to Regex("route=pl-ar"),
        "DIRECT_BATCH" to Regex("size=[123]"),
        "DIRECT_MEMORY" to Regex("rss_mb=[0-9]{1,6},available_mb=[0-9]{1,6}"),
        "DIRECT_SHARED_ROUTE" to Regex("reason=(QUALIFIED|MEMORY|UNQUALIFIED|NATIVE_FAILURE)"),
        "DIRECT_ADMISSION" to Regex("mode=(FULL|SINGLE|REFUSED),polls=[0-4],free_mb=[0-9]{1,6},required_mb=[0-9]{1,6}"),
        "DIRECT_MEMORY_PHASE" to Regex("stage=(ADMISSION|TOKENIZER|ENCODER|FIRST_DECODER|CACHED_DECODER|OTHER),extra_mb=[0-9]{1,3},reason=(INVALID|RSS|SYSTEM|FREE)"),
        "DIRECT_RECLAIM_PHASE" to Regex("stage=(ADMISSION|TOKENIZER|ENCODER|FIRST_DECODER|CACHED_DECODER|OTHER),ok=(true|false)"),
        "DIRECT_RECLAIM_FREE" to Regex("before_mb=[0-9]{1,6},after_mb=[0-9]{1,6}"),
        "DIRECT_RECLAIM_RSS" to Regex("before_mb=[0-9]{1,6},after_mb=[0-9]{1,6}"),
        "DIRECT_DEADLINE" to Regex("reason=budget"),
        "CAPTION_BATCH" to Regex("windows=[0-9]{1,2},dropped=[0-9]{1,2},audio_ms=[0-9]{1,6}"),
        "CAPTION_LATENCY" to Regex("audio_ms=[0-9]{1,6},speech_ms=[0-9]{1,6},text_ms=[0-9]{1,6}"),
        "CAPTION_SKIP" to Regex("reason=(stale_or_oversize|translation_cooldown|speech_empty|unsupported_language|lag|translated_empty|stale_after_decode)"),
        "VOSK_WINDOW" to Regex("audio_ms=[0-9]{1,6},accepted_ms=[0-9]{1,6},partial=(true|false)")
    )

    private val groupSummary = Regex("n=[0-9]{1,9},audio_ms=[0-9]{1,12},wall_ms=[0-9]{1,12},ready=[0-9]{1,9}")
    private val summaryPatterns = mapOf(
        "RESIDENT_WORK_TOTAL" to Regex("audio_ms=[0-9]{1,12},speech_ms=[0-9]{1,12},text_ms=[0-9]{1,12}"),
        "RESIDENT_CUES_TOTAL" to Regex("attempts=[0-9]{1,9},accepted=[0-9]{1,9},rejected=[0-9]{1,9},queue_drop=[0-9]{1,9}"),
        "RESIDENT_FLOW_TOTAL" to Regex("reset=[0-9]{1,9},missing_ms=[0-9]{1,12},epoch_drop=[0-9]{1,9}"),
        "RESIDENT_AGE_TOTAL" to Regex("n=[0-9]{1,9},start_max_ms=[0-9]{1,12},end_max_ms=[0-9]{1,12}"),
        "DIRECT_MT_OPEN_TOTAL" to Regex("n=[0-9]{1,9},graph_ms=[0-9]{1,12},setup_ms=[0-9]{1,12},check_ms=[0-9]{1,12}"),
        "DIRECT_MT_RUN_TOTAL" to Regex("enc_ms=[0-9]{1,12},first_ms=[0-9]{1,12},past_ms=[0-9]{1,12},steps=[0-9]{1,9}"),
        "DIRECT_THREAD_TIMING_TOTAL" to Regex("t1_ok=[0-9]{1,9},t1_ms=[0-9]{1,12},t2_ok=[0-9]{1,9},t2_ms=[0-9]{1,12}"),
        "DIRECT_THREADS_TOTAL" to Regex("qualified=(true|false),t1=[0-9]{1,9},t2=[0-9]{1,9},reason=(ORIGINAL|UNQUALIFIED|CPU|THERMAL|MEMORY|WARMUP|COOLDOWN|BALANCED)"),
        "DIRECT_SHARED_TOTAL" to Regex("mode=(SHARED|ORIGINAL),shared=[0-9]{1,9},original=[0-9]{1,9},fallback=[0-9]{1,9},verify_ms=[0-9]{1,12}"),
        "DIRECT_VOCAB_TOTAL" to Regex("build=[0-9]{1,9},reuse=[0-9]{1,9},build_ms=[0-9]{1,12}"),
        "DIRECT_MT_JVM_TOTAL" to Regex("input_ms=[0-9]{1,12},copy_ms=[0-9]{1,12},select_ms=[0-9]{1,12},output_ms=[0-9]{1,12}"),
        "DIRECT_BUDGET_TOTAL" to Regex("speech_drop=[0-9]{1,12},text_drop=[0-9]{1,12}"),
        "DIRECT_FRESH_TOTAL" to Regex("groups=[0-9]{1,9},windows=[0-9]{1,12},audio_ms=[0-9]{1,12}"),
        "DIRECT_SIGNAL_TOTAL" to Regex("skipped=[0-9]{1,9},audio_ms=[0-9]{1,12}"),
        "DIRECT_THREE_TOTAL" to groupSummary,
        "DIRECT_FOUR_TOTAL" to groupSummary,
        "DIRECT_SIX_TOTAL" to groupSummary,
        "DIRECT_DISCARD_TOTAL" to Regex("active_ms=[0-9]{1,12},closing_ms=[0-9]{1,12},send_fail_ms=[0-9]{1,12}"),
        "DIRECT_VOSK_TOTAL" to Regex("n=[0-9]{1,9},audio_ms=[0-9]{1,12},decode_ms=[0-9]{1,12},setup_ms=[0-9]{1,12}"),
        "DIRECT_TRIAL_TOTAL" to Regex("target4=[0-9]{1,9},target6=[0-9]{1,9},full3=[0-9]{1,9},full4=[0-9]{1,9},full6=[0-9]{1,9}"),
        "DIRECT_WARM_TOTAL" to Regex("warm=[0-9]{1,9},speech_only=[0-9]{1,9}"),
        "DIRECT_INPUT_TOTAL" to Regex("received=[0-9]{1,12},received_ms=[0-9]{1,12},drop_ms=[0-9]{1,12}"),
        "DIRECT_COVERAGE_TOTAL" to Regex("timed_ms=[0-9]{1,12},pre_drop_ms=[0-9]{1,12}"),
        "DIRECT_TOTAL" to Regex("groups=[0-9]{1,9},audio_ms=[0-9]{1,12},ready=[0-9]{1,9},stale=[0-9]{1,9}"),
        "DIRECT_LOSS_TOTAL" to Regex("pre=[0-9]{1,9},rejected=[0-9]{1,9},overflow=[0-9]{1,9}"),
        "DIRECT_AUDIO_TOTAL" to Regex("count=[0-9]{1,12}"),
        "DIRECT_TIMING_TOTAL" to Regex("n=[0-9]{1,9},wall_ms=[0-9]{1,12},speech_ms=[0-9]{1,12},text_ms=[0-9]{1,12}")
    )

    internal fun performanceLine(line: String): Triple<String, Long, String>? {
        if (line.length > 120) return null
        val parts = line.split(" | ", limit = 3)
        if (parts.size != 3 || !parts[1].endsWith(" ms")) return null
        val elapsed = parts[1].removeSuffix(" ms").toLongOrNull() ?: return null
        if (elapsed !in 0L..600_000L || performancePatterns[parts[0]]?.matches(parts[2]) != true) return null
        return Triple(parts[0], elapsed, parts[2])
    }

    fun performance() = Bundle().apply {
        val lines = CaptionDiagnosticJournal.snapshot().filter { performanceLine(it) != null }.takeLast(8)
        putStringArrayList("captionPerformance", ArrayList(lines))
        putStringArrayList("captionTotals", ArrayList(CaptionDiagnosticJournal.summaries()))
    }

    internal fun summaryLine(line: String): Triple<String, Long, String>? {
        if (line.length > 120) return null
        val parts = line.split(" | ", limit = 3)
        if (parts.size != 3 || parts[1] != "0 ms" || summaryPatterns[parts[0]]?.matches(parts[2]) != true) return null
        return Triple(parts[0], 0L, parts[2])
    }

    @Synchronized fun readPerformance(data: Bundle) {
        data.getStringArrayList("captionTotals")?.takeLast(summaryPatterns.size).orEmpty().forEach { line ->
            summaryLine(line)?.let { (stage, elapsed, detail) -> CaptionDiagnosticJournal.record(stage, elapsed, detail) }
        }
        val lines = data.getStringArrayList("captionPerformance")?.takeLast(8).orEmpty()
            .filter { performanceLine(it) != null }
        if (lines.isEmpty() || lines == lastPerformance) return
        val overlap = (minOf(lastPerformance.size, lines.size) downTo 0).first {
            lastPerformance.takeLast(it) == lines.take(it)
        }
        lines.drop(overlap).forEach { line ->
            performanceLine(line)?.let { (stage, elapsed, detail) ->
                CaptionDiagnosticJournal.record(stage, elapsed, detail)
            }
        }
        lastPerformance = lines
    }

    @Synchronized fun resetPerformance() {
        lastPerformance = emptyList()
        lastMemory = emptyList()
        CaptionDiagnosticJournal.clearDirectTotals()
    }

    fun send(to: Messenger, type: Int, id: Int, from: Messenger? = null, data: Bundle = Bundle()) {
        val message = Message.obtain(null, type, id, 0)
        message.replyTo = from
        message.data = data
        to.send(message)
    }

    fun stopData(origin: CaptionStopOrigin) = Bundle().apply { putInt("captionStopOrigin", origin.code) }
    fun stopOrigin(data: Bundle): CaptionStopOrigin =
        CaptionStopOrigin.fromCode(data.getInt("captionStopOrigin", -1))
            .takeUnless { it == CaptionStopOrigin.UNKNOWN } ?: CaptionStopOrigin.CLIENT_STOP

    fun state(value: CaptionPipelineState) = Bundle().apply {
        putSerializable("state", value)
        putAll(performance())
        val measurements = CaptionDiagnosticJournal.snapshot()
            .filter { it.startsWith("VOSK_MEMORY |") }.takeLast(3)
            .map { it.substringAfter(" ms | ", "") }
        putStringArrayList("voskMemory", ArrayList(measurements))
    }

    @Suppress("DEPRECATION")
    @Synchronized fun read(data: Bundle): CaptionPipelineState? {
        data.classLoader = CaptionPipelineState::class.java.classLoader
        val value = data.getSerializable("state") as? CaptionPipelineState ?: return null
        readPerformance(data)
        val measurements = data.getStringArrayList("voskMemory")?.takeLast(3).orEmpty()
            .filter { it.length <= 64 && memoryFormat.matches(it) }
        if (measurements.isNotEmpty() && measurements != lastMemory) {
            measurements.forEach { CaptionDiagnosticJournal.record("VOSK_MEMORY", 0, it) }
            lastMemory = measurements
        }
        return value
    }
}
