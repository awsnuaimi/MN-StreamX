package mnstudio.apps.mnstreamx.domain.diagnostics

import mnstudio.apps.mnstreamx.domain.model.HomeLanguage
import mnstudio.apps.mnstreamx.domain.caption.CaptionDiagnosticJournal
import java.time.Instant
import mnstudio.apps.mnstreamx.domain.performance.LivePlaybackHealthRecorder
import mnstudio.apps.mnstreamx.domain.performance.LivePlaybackHealthSession
import mnstudio.apps.mnstreamx.domain.performance.LivePlaybackHistoryEntry
import mnstudio.apps.mnstreamx.domain.performance.LivePlaybackInterruption
import mnstudio.apps.mnstreamx.domain.performance.LivePlaybackInterruptionOutcome
import mnstudio.apps.mnstreamx.domain.performance.PerformanceReport

object DiagnosticReport {
    const val MAX_BYTES = 64 * 1024
    fun build(snapshot: DiagnosticSnapshot, source: DiagnosticSource, active: String?, checks: List<DiagnosticCheck>,
        events: List<DiagnosticEvent>, language: HomeLanguage): String {
        val text = DiagnosticText(language)
        // Take one caption snapshot even if the portable report needs fewer live incident details.
        val captionMeasurements = CaptionDiagnosticJournal.snapshot()
        fun currentReport(detailLimit: Int, auditLimit: Int = 16) = buildString {
            appendLine("MN StreamX — ${text.title()}")
            appendLine(text.privacy());appendLine(text.sessionNote());appendLine()
            appendLine(text.device())
            DiagnosticSummary.rows(snapshot,text).forEach { (name,value) -> appendLine("$name: $value") }
            appendLine("${text.current()}: ${source.name}");appendLine()
            appendLine("LIVE_STABILITY_SCHEMA | S6 | format_audit=${snapshot.formatAudit != null} | storage_scan=${snapshot.appStorage != null}")
            appendLine(text.text("S5.2: الارتباط الزمني ليس سبباً مثبتاً؛ الاستعادة المبكرة لا تغير قيم المخزن أو حدود التحميل.",
                "S5.2: temporal correlation is not proof of cause; early recovery does not change buffer values or loading limits.",
                "S5.2: Zeitlicher Zusammenhang ist kein Ursachennachweis; frühe Wiederherstellung ändert weder Pufferwerte noch Ladegrenzen."))
            snapshot.liveSettings?.let { settings ->
                appendLine("LIVE_STABILITY_SETTINGS | format=${settings.format} | buffer=${settings.buffer} | fallback=${settings.fallback} | reconnect=${settings.reconnect}")
                appendLine(text.text("S6: الإعدادات للجهاز؛ تسري عند الاختيار التالي. حماية الموارد وإذن المصدر لا يتغيران.",
                    "S6: device settings apply on the next selection; resource protection and source permission remain active.",
                    "S6: Geräteeinstellungen gelten bei der nächsten Senderwahl; Ressourcen- und Zugriffsschutz bleiben aktiv."))
            }
            if (snapshot.runtimeFaults.isNotEmpty()) appendLine(text.text(
                "S6: لقطة عند إبلاغ المشغّل بالخطأ 1004؛ قد يكون قد أفرغ مسارات الوسائط. ليست إثباتاً للسبب.",
                "S6: snapshot when error 1004 is reported; tracks may already be cleared. Not proof of cause.",
                "S6: Momentaufnahme bei Fehler 1004; Spuren können bereits entfernt sein. Kein Ursachennachweis."))
            snapshot.runtimeFaults.take(LiveRuntimeFaults.LIMIT).forEach { fault ->
                appendLine("LIVE_RUNTIME_CHECK | at=${fault.atMs.reportTime()} | code=1004 | cause=${fault.cause} | state=${fault.state}" +
                    " | buffer_ms=${fault.bufferedMs?.reportDuration() ?: "-"} | playing=${fault.playing} | loading=${fault.loading}" +
                    " | video=${fault.videoSelected} | audio=${fault.audioSelected} | decoder_present=${fault.videoDecoderPresent} | codec=${fault.codec}")
            }
            snapshot.appStorage?.let { storage ->
                appendLine(text.text("S5.1: أحجام الملفات المنطقية الخاصة بالتطبيق؛ لا تشمل APK أو التخزين الخارجي، والنتيجة قد تكون جزئية.",
                    "S5.1: logical private app file sizes; excludes APK and external storage; scan may be partial.",
                    "S5.1: logische private App-Dateigrößen; ohne APK und externen Speicher; Scan kann unvollständig sein."))
                appendLine("APP_STORAGE_BREAKDOWN | entries=${storage.entries} | partial=${storage.partial} | " +
                    storage.bytes.entries.joinToString(" | ") { "${it.key.name.lowercase(java.util.Locale.ROOT)}_bytes=${it.value}" })
                if (storage.details.isNotEmpty()) appendLine("APP_STORAGE_DETAILS | " +
                    storage.details.entries.joinToString(" | ") { "${it.key.name.lowercase(java.util.Locale.ROOT)}_bytes=${it.value}" })
                appendLine()
            }
            snapshot.formatAudit?.let { audit ->
                appendLine(text.text("S5.1: أحدث قرارات الصيغة، وقد تخص جلسة سابقة. OUTPUT_RESUMED أول تقدم فقط؛ VERIFIED تحقق بالقراءة بعد الكتابة، لا ضمان لاستمرار الحفظ عند فقد الطاقة.",
                    "S5.1: latest format decisions, possibly from earlier sessions. OUTPUT_RESUMED is first progress only; VERIFIED means read-back matched, not a power-loss guarantee.",
                    "S5.1: letzte Formatentscheidungen, ggf. aus früheren Sitzungen. OUTPUT_RESUMED ist erster Fortschritt; VERIFIED bedeutet erfolgreiche Rückleseprüfung, keine Stromausfallgarantie."))
                appendLine("LIVE_FORMAT_MEMORY_READ | initial=${audit.memoryRead} | hits=${audit.hits} | misses=${audit.misses} | expired=${audit.expired} | loading=${audit.loading}")
                appendLine("LIVE_FORMAT_HISTORY | read=${audit.historyRead} | last_write=${audit.historyWrite ?: "-"} | retained=${audit.events.size} | shown=${audit.events.size.coerceAtMost(auditLimit)} | memory_rejected=${audit.memoryRejected} | history_rejected=${audit.historyRejected}")
                audit.events.take(auditLimit).forEach { e ->
                    val marker = when (e.kind) {
                        mnstudio.apps.mnstreamx.domain.performance.FormatAuditKind.MEMORY_WRITE,
                        mnstudio.apps.mnstreamx.domain.performance.FormatAuditKind.MEMORY_INVALIDATE -> "LIVE_FORMAT_MEMORY_WRITE"
                        mnstudio.apps.mnstreamx.domain.performance.FormatAuditKind.BLOCKED -> "LIVE_FORMAT_SWITCH_BLOCKER"
                        mnstudio.apps.mnstreamx.domain.performance.FormatAuditKind.ERROR -> "LIVE_FORMAT_ERROR_DECISION"
                        else -> "LIVE_FORMAT_SWITCH_OUTCOME"
                    }
                    appendLine("  $marker | kind=${e.kind} | at=${e.atMs.reportTime()} | from=${e.from} | to=${e.to} | reason=${e.reason ?: "-"} | blocker=${e.blocker} | code=${e.code} | trial_at=${e.trialAtMs.takeIf { it > 0 }?.reportTime() ?: "-"} | disk=${e.disk ?: "-"} | eligible=${e.eligibleErrors} | pending=${e.pending ?: "-"} | HTTP=${e.httpStatus ?: "-"} | retryable=${e.retryable ?: "-"}")
                }
                appendLine()
            }
            snapshot.images?.let { images ->
                appendLine(ImageDiagnosticReport.title(text));appendLine(ImageDiagnosticReport.note(text))
                ImageDiagnosticReport.rows(images,text).forEach { (name,value) -> appendLine("$name: $value") }
                appendLine()
            }
            if (snapshot.performance.isNotEmpty()) {
                appendLine(PerformanceReport.title(language));appendLine(PerformanceReport.note(language))
                PerformanceReport.rows(snapshot.performance).forEach { appendLine(it) };appendLine()
            }
            if (snapshot.liveHealth.isNotEmpty()) {
                appendLine(text.text("صحة تشغيل Live TV (آخر 8 جلسات)",
                    "Live TV playback health (last 8 selections)",
                    "Live-TV-Wiedergabezustand (letzte 8 Auswahlen)"))
                appendLine(text.text("قياسات جلسة التطبيق فقط؛ ليست دليلًا على سبب انقطاع البث.",
                    "Process-local measurements; not proof of a stream outage cause.",
                    "Messwerte dieser App-Sitzung; keine Aussage zur Ursache eines Streamausfalls."))
                appendLine(text.text(
                    "التوقّفات بعد بدء التشغيل، والأحدث أولاً. عند تداخل انقطاع الشبكة مع مهلة الخادم، يُحتسب الوقت ضمن انتظار الشبكة. ينتهي فتح الاتصال عند أول استجابة HTTP ناجحة.",
                    "Interruptions after playback begins, newest first. Network wait takes priority over overlapping server cooldown. Connecting ends at the first successful HTTP response.",
                    "Unterbrechungen nach Wiedergabebeginn, neueste zuerst. Bei gleichzeitiger Netz- und Server-Wartezeit zählt die Netzwartezeit. Der Verbindungsaufbau endet mit der ersten erfolgreichen HTTP-Antwort."
                ))
                appendLine(text.text(
                    "أول خطأ وآخر خطأين لكل توقّف. المحاولة 0 تسبق إعادة الاتصال. WATCHDOG مؤقّت داخل التطبيق، وNETWORK_TIMEOUT مهلة اتصال أو قراءة أبلغ عنها المشغّل.",
                    "First and last two errors per interruption. Attempt 0 is before reconnecting. WATCHDOG is the app timer; NETWORK_TIMEOUT is a connection or read timeout reported by the player.",
                    "Erster und letzte zwei Fehler je Unterbrechung. Versuch 0 liegt vor dem erneuten Verbindungsaufbau. WATCHDOG ist der App-Timer; NETWORK_TIMEOUT ist ein vom Player gemeldetes Verbindungs- oder Lesezeitlimit."
                ))
                appendLine(text.text(
                    "OUTPUT_PROBE يؤكد 3 عينات خلال ثانيتين على الأقل؛ يبدأ Watchdog من أول اشتباه. BUFFER_LEVEL من وقت الوسائط. TRANSFER لآخر محاولة فقط ويشمل بيانات قوائم HLS؛ active_kbps ليس سعة الإنترنت. declared_kbps من المسارات المحددة إذا عُرفت؛ لا يُجمع عدد من جودات HLS البديلة.",
                    "OUTPUT_PROBE confirms 3 consecutive misses spanning at least 2 s; watchdog starts at the first suspect. BUFFER_LEVEL is media time. TRANSFER is last attempt only, includes HLS playlists; active_kbps is not link capacity. declared_kbps is known selected-track bitrate, not a sum of adaptive alternatives.",
                    "OUTPUT_PROBE bestätigt 3 aufeinanderfolgende Fehlmessungen über mindestens 2 s; Watchdog ab erster Fehlmessung. BUFFER_LEVEL ist Medienzeit. TRANSFER gilt nur für den letzten Versuch, inklusive HLS-Listen; active_kbps ist keine Netzkapazität. declared_kbps ist die bekannte Bitrate ausgewählter Spuren, ohne Summe adaptiver Alternativen."
                ))
                appendLine(text.text(
                    "STABILITY S2 للمراقبة فقط: مدة التقدم على شبكة موثقة، Buffer منخفض عند بداية الانقطاع، إشارات منفصلة للاتصال والرفض؛ الدرجة تخص القناة وصيغة البث والتقاط صوت الترجمة، وليست حكمًا على السيرفر. provider_5xx_channels عدد قنوات مختلفة خلال 30 دقيقة؛ لا تُصدّر المعرّفات.",
                    "STABILITY S2 observes only: validated-network progress, low buffer at incident onset, separate connection/access signals. Score is per channel, stream format and caption tap, not a server verdict. provider_5xx_channels counts distinct channels over 30 min; identifiers are never exported.",
                    "STABILITY S2 beobachtet nur: Fortschritt bei validiertem Netz, niedriger Puffer beim Störungsbeginn, getrennte Netz-/Zugriffssignale. Wert je Kanal, Streamformat und Untertitel-Audioabgriff; kein Serverurteil. provider_5xx_channels zählt verschiedene Kanäle in 30 Min.; keine Kennungen im Bericht."
                ))
                appendLine(text.text(
                    "S3: القيم الزمنية المطلوبة وليست ضماناً للمخزن الفعلي؛ هدف 24 MiB ليس سقف RAM صارماً. التراجع للملف العادي عند ضغط الموارد دون إعادة اتصال.",
                    "S3: requested media-buffer targets, not guaranteed occupancy; 24 MiB is not a hard RAM cap. Resource pressure restores normal without reconnect.",
                    "S3: angeforderte Pufferziele, keine garantierte Füllung; 24 MiB ist keine harte RAM-Grenze. Bei Ressourcenknappheit Normalprofil ohne Neuverbindung."
                ))
                appendLine(text.text(
                    "S4.1: فجوات البيانات لآخر محاولة أثناء جسم استجابة نشط (≥2 ثانية) لا تعني توقف الشبكة؛ قد يتوقف القارئ طبيعياً. headers من بدء الطلب إلى أول رؤوس استجابة. FORMAT تخمين من الرابط. ALLOC عينات تخصيص LoadControl لا إجمالي RAM. ACTIVE وقت تقدم موضع التشغيل بين عينات متقاربة، لا عمر الجلسة. قياسات S4.1 للاستدلال فقط.",
                    "S4.1: last-attempt body callback gaps (≥2 s), not proof of network stall; reads may pause normally. headers measures call start to first response headers. FORMAT is a URL hint. ALLOC samples LoadControl allocation, not total RAM. ACTIVE counts position progress between nearby samples, not selection age. S4.1 measurements are observational.",
                    "S4.1: Datenlücken des letzten Versuchs (≥2 s) während aktiver Antwortkörper, kein Beweis für Netzstillstand; Lesepausen möglich. headers: Aufruf bis erste Antwortheader. FORMAT ist ein URL-Hinweis. ALLOC: LoadControl-Zuteilung, nicht gesamter RAM. ACTIVE: Positionsfortschritt zwischen nahen Messungen, nicht Sitzungsalter. S4.1-Messungen dienen der Beobachtung."
                ))
                appendLine(text.text(
                    "S4.2: HLS مؤكدة من manifest عند توفره. الاحتياطي طلب موضع بداية فقط، لا ضمان للـ offset. فترات التحميل المرصودة لآخر محاولة لا تقيس زمن نشر المقاطع لدى الخادم.",
                    "S4.2: HLS confirmed by manifest when available. Reserve is a startup seek request, not guaranteed offset. Last-attempt load intervals are not server segment publication time.",
                    "S4.2: HLS durch Manifest bestätigt, falls verfügbar. Reserve ist ein Startpositionswunsch, kein garantierter Offset. Ladeintervalle des letzten Versuchs messen keine Segmentfreigabezeit des Servers."))
                appendLine(text.text(
                    "S4.3: window_distance مسافة داخل نافذة الوسائط وليست تأخر البث الحقيقي. after_headers لكل طلب HTTP مكتمل من آخر رؤوس حتى نهاية الطلب، لا يخص Playlist وحدها. window_priority طلب استعادة سريع محدود؛ لا يتجاوز رفض الوصول أو مهلة الخادم.",
                    "S4.3: window_distance is relative to the media window, not real live latency. after_headers is last response headers to successful HTTP call end, across all calls, not playlist-only. window_priority is a bounded expedited retry request; server cooldown/access rules still apply.",
                    "S4.3: window_distance ist Abstand im Medienfenster, keine echte Live-Latenz. after_headers: letzte Antwortheader bis erfolgreicher HTTP-Aufrufabschluss, alle Aufrufe, nicht nur Playlist. window_priority ist ein begrenzter schneller Neuversuch unter Beachtung der Serverwartezeit und Zugriffsregeln."))
                appendLine(text.text(
                    "S4.4: المدة فوق 120 ثانية مشكوك فيها؛ الأصل محفوظ، ولا تُصحّح طوابع الوسائط. read_wait يقيس استدعاء read لا الشبكة وحدها. الاستعادة المبكرة مشروطة بمخزن منخفض وطلب قراءة نشط وشبكة موثقة؛ بقية المهل ثابتة.",
                    "S4.4: media durations over 120 s are suspect; raw values retained, timestamps not rewritten. Read waits measure read calls, not just network. Early recovery requires low buffer, pending read and validated network; other timeouts unchanged.",
                    "S4.4: Medienzeiten über 120 s sind verdächtig; Rohwerte bleiben, Zeitstempel unverändert. Read-Wartezeit misst Leseaufrufe, nicht nur das Netz. Früher Watchdog nur bei niedrigem Puffer, offenem Leseaufruf und validiertem Netz; andere Fristen unverändert."))
                appendLine(text.text(
                    "S5: الصيغ المسموحة من استيراد XTREAM صريح؛ لا تبديل دون BOTH. learned_queued طلب حفظ لا ضمان كتابة. عند mixed لا يُدرّب S2 من الجلسة؛ المخزن والصيغة الحالية لآخر محاولة.",
                    "S5: formats explicitly confirmed by XTREAM import; no fallback without BOTH. learned_queued is a write request, not disk confirmation. Mixed selections do not train S2; current format/profile refer to the latest attempt.",
                    "S5: Formate durch XTREAM-Impo