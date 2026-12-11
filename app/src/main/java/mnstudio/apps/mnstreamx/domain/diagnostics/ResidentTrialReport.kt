package mnstudio.apps.mnstreamx.domain.diagnostics

import mnstudio.apps.mnstreamx.domain.caption.ResidentTrialSnapshot
import mnstudio.apps.mnstreamx.domain.caption.ResidentActivationSnapshot
import java.time.Instant
import mnstudio.apps.mnstreamx.domain.model.HomeLanguage

/** Fixed labels, enums, booleans and bounded numbers. A saved phase is not proof of a running process. */
object ResidentTrialReport {
    /** Decorate the existing exporter instead of replacing its live-TV/S1 reporting implementation. */
    fun build(snapshot: DiagnosticSnapshot, source: DiagnosticSource, active: String?, checks: List<DiagnosticCheck>,
        events: List<DiagnosticEvent>, language: HomeLanguage): String {
        if (snapshot.residentCaption == null && snapshot.residentTrialArmed == null && snapshot.residentActivation == null)
            return DiagnosticReport.build(snapshot, source, active, checks, events, language)
        val text = DiagnosticText(language)
        val extra = buildString {
            appendLine()
            appendLine(text.text("آخر محاولة محفوظة للمسار المقيم", "Last saved resident caption attempt",
                "Letzter gespeicherter Versuch mit residenten Untertiteln"))
            appendLine(text.text("قد تخص تشغيلاً سابقاً. هذه آخر حالة حُفظت؛ STARTING أو AUDIO لا يثبتان أن العملية لا تزال تعمل. pending يصف تفعيلًا لم يُستهلك فقط.",
                "May belong to a previous process. This is the last saved state; STARTING or AUDIO does not prove a running process. pending means an unused activation only.",
                "Kann aus einer früheren Sitzung stammen. Letzter gespeicherter Zustand; STARTING oder AUDIO beweist keinen laufenden Prozess. pending bezeichnet nur eine ungenutzte Aktivierung."))
            lines(snapshot.residentCaption, snapshot.residentTrialArmed, snapshot.residentActivation).forEach { appendLine(it) }
        }
        // Keep the existing 64 KiB cap and all current-session data. If needed, make room
        // by reducing only the oldest optional saved interruption rows, as the base exporter does.
        var saved = snapshot.savedLiveInterruptions
        while (true) {
            val base = DiagnosticReport.build(snapshot.copy(savedLiveInterruptions = saved), source, active, checks, events, language)
            if ((base + extra).toByteArray(Charsets.UTF_8).size <= DiagnosticReport.MAX_BYTES) return base + extra
            if (saved.isEmpty()) return base // Core diagnostics take priority in an already full report.
            saved = saved.dropLast(1)
        }
    }
    fun lines(record: ResidentTrialSnapshot?, armed: Boolean?, activation: ResidentActivationSnapshot? = null): List<String> = buildList {
        armed?.let { add("RESIDENT_ARMED | pending=$it") }
        activation?.let {
            add("RESIDENT_ACTIVATION | state=${it.state},reason=${it.reason}")
            add("RESIDENT_ACTIVATION_BUILD | version_code=${it.buildCode.coerceIn(0, 9_999_999_999_999L)}")
            add("RESIDENT_ACTIVATION_AT | at=${Instant.ofEpochMilli(it.atMs.coerceIn(0, 4_102_444_800_000L))}")
        }
        if (record == null) { add("RESIDENT_LAST | state=NOT_RECORDED"); return@buildList }
        fun n(value: Long) = value.coerceIn(0, 999_999_999_999)
        add("RESIDENT_LAST | phase=${record.phase},stage=${record.stage},reason=${record.reason}")
        add("RESIDENT_LAST_BUILD | version_code=${n(record.buildCode)}")
        if (record.liveValidation) add("RESIDENT_LAST_MODE | mode=LIVE_VALIDATION,mt_threads=2,limit_ms=300000")
        if (record.segmentationBounded) {
            add("RESIDENT_LAST_SEGMENTS | policy=bounded_v1,natural=${n(record.naturalCuts)},acoustic=${n(record.acousticCuts)},forced=${n(record.forcedCuts)},empty=${n(record.forcedEmpty)}")
            add("RESIDENT_LAST_SEGMENT_TIMING | max_ms=${n(record.maxUtteranceMs)},timestamp_repairs=${n(record.timestampRepairs)},target_ms=6000")
        }
        add("RESIDENT_LAST_CANCEL | origin=${record.stopOrigin}")
        add("RESIDENT_LAST_START | at=${Instant.ofEpochMilli(record.startedAtMs.coerceIn(0, 4_102_444_800_000L))}")
        add("RESIDENT_LAST_INPUT | consumed=${record.consumed},pcm=${record.pcm},audio_ms=${n(record.audioMs)}")
        add("RESIDENT_LAST_WORK | elapsed_ms=${n(record.elapsedMs)},attempts=${n(record.attempts)},accepted=${n(record.accepted)},rejected=${n(record.rejected)}")
        add("RESIDENT_LAST_TIMING | speech_ms=${n(record.speechMs)},text_ms=${n(record.textMs)}")
        add("RESIDENT_LAST_DEADLINE | kind=${record.deadlineKind},value=${n(record.deadlineValue)},limit=${n(record.deadlineLimit)}")
        add("RESIDENT_LAST_FLOW | queue_drop=${n(record.queueDrops)},reset=${n(record.resets)},missing_ms=${n(record.missingMs)}")
        add("RESIDENT_LAST_MEMORY | rss_kib=${n(record.rssKiB)},hwm_kib=${n(record.hwmKiB)},peak_pss_kib=${n(record.peakPssKiB)},guard=${record.refusal}")
        add("RESIDENT_LAST_AGE | start_max_ms=${n(record.startAgeMs)},end_max_ms=${n(record.endAgeMs)}")
    }
}
