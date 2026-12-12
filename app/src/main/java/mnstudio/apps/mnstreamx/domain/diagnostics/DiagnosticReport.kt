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
        fun currentReport(detailLimit: Int, auditLimit: Int = 16, eventLimit: Int = DiagnosticJournal.LIMIT, compactNotes: Boolean = false) = buildString {
            appendLine("MN StreamX — ${text.title()}")
            appendLine(text.privacy());appendLine(text.sessionNote());appendLine()
            appendLine(text.device())
            DiagnosticSummary.rows(snapshot,text).forEach { (name,value) -> appendLine("$name: $value") }
            appendLine("${text.current()}: ${source.name}");appendLine()
            appendLine("LIVE_STABILITY_SCHEMA | S8.4 | format_audit=${snapshot.formatAudit != null} | storage_scan=${snapshot.appStorage != null}")
            appendLine(text.text("S5.2: الارتباط الزمني ليس سبباً مثبتاً؛ الاستعادة المبكرة لا تغير قيم المخزن أو حدود التحميل.",
                "S5.2: temporal correlation is not proof of cause; early recovery does not change buffer values or loading limits.",
                "S5.2: Zeitlicher Zusammenhang ist kein Ursachennachweis; frühe Wiederherstellung ändert weder Pufferwerte noch Ladegrenzen."))
            if (snapshot.liveSettings == null) appendLine("LIVE_STABILITY_SETTINGS | status=UNAVAILABLE")
            snapshot.liveSettings?.let { settings ->
                appendLine("LIVE_STABILITY_SETTINGS | status=AVAILABLE | format=${settings.format} | buffer=${settings.buffer} | fallback=${settings.fallback} | reconnect=${settings.reconnect}")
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
                    " | video=${fault.videoSelected} | audio=${fault.audioSelected} | decoder_present=${fault.videoDecoderPresent} | codec=${fault.codec} | site=${fault.site} | bounded_retry=${fault.boundedRetry}")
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
            snapshot.longLiveSelections.take(LivePlaybackHealthRecorder.LONG_LIMIT).forEach { old ->
                appendLine("LIVE_LONG_SELECTION | duration_ms=${old.durationMs.reportDuration()} | valid_play_ms=${old.validPlayMs?.reportDuration() ?: "-"}" +
                    " | interruptions=${old.interruptions} | retries=${old.retries} | errors=${old.errors} | format=${old.format ?: "-"} | suspect_n=${old.suspectSamples} | observed_ms=${old.observedMs?.reportDuration() ?: "-"} | terminal_idle_ms=${old.terminalIdleMs.reportDuration()}")
            }
            snapshot.images?.let { images ->
                appendLine(ImageDiagnosticReport.title(text));appendLine(ImageDiagnosticReport.note(text))
                ImageDiagnosticReport.rows(images,text).forEach { (name,value) -> appendLine("$name: $value") }
                appendLine()
            }
            if (snapshot.performance.isNotEmpty()) {
                appendLine(PerformanceReport.title(language))
                if (!compactNotes) appendLine(PerformanceReport.note(language)) else appendLine(text.text(
                    "قياسات محدودة لكل مسار؛ P50/P95 للنجاحات فقط. ACTIVITY_TO_HOME_WALL يشمل انتظار المستخدم؛ HOME_ENTRY_READY جاهزية Home في المقدمة لا زمن CPU. FIRST_FRAME للاختيار وLIVE_ATTEMPT_FIRST_FRAME للمحاولة. طلب XTREAM_CAPABILITY_CHECK لا يحمل الكتالوج. إشارات الإطار ليست إثبات عرض المحتوى.",
                    "Bounded samples per path; p50/p95 are successes only. ACTIVITY_TO_HOME_WALL may include user wait; HOME_ENTRY_READY is foreground readiness, not CPU time. FIRST_FRAME is per selection, LIVE_ATTEMPT_FIRST_FRAME per attempt. XTREAM_CAPABILITY_CHECK excludes lists. Frame signals do not prove content displayed.",
                    "Begrenzte Messwerte je Pfad; p50/p95 nur Erfolge. ACTIVITY_TO_HOME_WALL kann Benutzerwartezeit enthalten; HOME_ENTRY_READY misst Vordergrundbereitschaft, keine CPU-Zeit. FIRST_FRAME je Auswahl, LIVE_ATTEMPT_FIRST_FRAME je Versuch. XTREAM_CAPABILITY_CHECK ohne Listen. Frame-Signale belegen keine Inhaltsanzeige."))
                PerformanceReport.rows(snapshot.performance).forEach { appendLine(it) };appendLine()
            }
            if (snapshot.liveHealth.isNotEmpty()) {
                appendLine(text.text("صحة تشغيل Live TV (آخر 8 جلسات)",
                    "Live TV playback health (last 8 selections)",
                    "Live-TV-Wiedergabezustand (letzte 8 Auswahlen)"))
                appendLine(text.text("قياسات جلسة التطبيق فقط؛ ليست دليلًا على سبب انقطاع البث.",
                    "Process-local measurements; not proof of a stream outage cause.",
                    "Messwerte dieser App-Sitzung; keine Aussage zur Ursache eines Streamausfalls."))
                if (!compactNotes) {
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
                        "S5: Formate durch XTREAM-Import explizit bestätigt; kein Wechsel ohne BOTH. learned_queued ist ein Speicherauftrag, keine Schreibbestätigung. Gemischte Auswahlen trainieren S2 nicht; aktuelles Format/Pufferprofil gelten für den letzten Versuch."))
                } else appendLine(text.text(
                    "REPORT_NOTES_COMPACT: اختُصرت الشروح للحفاظ على القياسات. الانقطاعات بعد تقدم التشغيل؛ الأول وآخر خطأين؛ WATCHDOG مؤقت التطبيق. فجوات HTTP والقراءة لا تثبت توقف الشبكة. 24 MiB هدف تخصيص وليس سقف RAM؛ المخزن وقت وسائط، والقيم فوق 120 ثانية مشكوك فيها. TRANSFER لآخر محاولة وليس سعة الإنترنت. S2 ليس حكمًا على المزود؛ HLS window_distance ليست التأخر الحقيقي. لا تبديل دون BOTH، وlearned_queued ليس إثبات الكتابة. الاستعادة لا تتجاوز إذن التشغيل أو مهلة الخادم.",
                    "REPORT_NOTES_COMPACT: explanations shortened to preserve measurements. Interruptions follow confirmed output; first/last two errors; WATCHDOG is app timer. HTTP/read gaps do not prove network stalls. 24 MiB is an allocation target, not a RAM cap; buffer is media time, >120 s suspect. TRANSFER is last attempt, not link capacity. S2 is not a provider verdict; HLS window_distance is not live latency. No switch without BOTH; learned_queued is not disk confirmation. Recovery respects permission and server cooldown.",
                    "REPORT_NOTES_COMPACT: Erläuterungen gekürzt, Messwerte bleiben erhalten. Unterbrechungen nach bestätigtem Fortschritt; erster/letzte zwei Fehler; WATCHDOG ist App-Timer. HTTP-/Leselücken belegen keinen Netzausfall. 24 MiB ist Zuteilungsziel, keine RAM-Grenze; Puffer ist Medienzeit, >120 s verdächtig. TRANSFER letzter Versuch, keine Netzkapazität. S2 kein Anbieterurteil; HLS window_distance keine Live-Latenz. Kein Wechsel ohne BOTH; learned_queued ist keine Schreibbestätigung. Zugriff und Serverwartezeit bleiben geschützt."))
                if (detailLimit < LivePlaybackHealthSession.MAX_INTERRUPTION_DETAILS) {
                    appendLine(text.text(
                        "اختُصرت تفاصيل الانقطاعات الأقدم لكل جلسة لملاءمة حجم التقرير؛ الملخصات وقياسات الترجمة محفوظة.",
                        "Older interruption details per selection were shortened to fit the report; summaries and caption measurements are retained.",
                        "Ältere Störungsdetails je Auswahl wurden für die Berichtsgröße gekürzt; Zusammenfassungen und Untertitelmesswerte bleiben erhalten."
                    ))
                }
                appendLine(text.text(
                    "S8.4: الاستعادة الخاصة بـ1004 مرة واحدة لكل اختيار؛ نوع موضع الاستثناء ليس إثباتاً للسبب. حماية TS لا ترفع هدف الذاكرة. أزمنة المراقبة والانقطاع قد تتداخل؛ الزمن غير المرصود ليس انقطاعاً مثبتاً. تخصيص الذاكرة بعد reset لقطة لا إثبات تسريب.",
                    "S8.4: one special 1004 retry per selection; throw-site category is not proof of cause. TS guard does not raise the byte target. Observed and interruption time may overlap; unobserved time is not proven outage. Post-reset allocation is a snapshot, not proof of a leak.",
                    "S8.4: ein Sonderversuch bei 1004 je Auswahl; Fehlerort-Kategorie ist kein Ursachennachweis. TS-Schutz erhöht das Byteziel nicht. Beobachtungs- und Unterbrechungszeit können sich überschneiden; unbeobachtete Zeit ist kein belegter Ausfall. Zuteilung nach Reset ist eine Momentaufnahme, kein Lecknachweis."))
                snapshot.liveHealth.take(LivePlaybackHealthRecorder.LIMIT).forEachIndexed { index, item ->
                    val firstFrame = item.firstFrameMs?.coerceIn(0, 604_800_000)?.toString() ?: "-"
                    appendLine("#${index + 1} | duration=${item.durationMs.coerceIn(0, 604_800_000)} ms" +
                        " | firstFrame=$firstFrame ms | buffers=${item.bufferingEvents.coerceIn(0, 1_000_000)}" +
                        " | buffered=${item.bufferingMs.coerceIn(0, 604_800_000)} ms" +
                        " | maxBuffer=${item.longestBufferMs.coerceIn(0, 604_800_000)} ms" +
                        " | retries=${item.recoveryAttempts.coerceIn(0, 1_000_000)}" +
                        " | errors=${item.playerErrors.coerceIn(0, 1_000_000)} | finished=${item.finished}" +
                        " | interruptions=${item.interruptionCount.coerceIn(0, 1_000_000)}")
                    if (item.streamDetail != null || item.terminalIdleMs > 0L || item.interruptionElapsedMs > 0L) {
                        val observed = item.streamDetail?.observedMs?.reportDuration() ?: 0L
                        val terminal = item.terminalIdleMs.reportDuration()
                        val other = (item.durationMs.reportDuration() - observed - terminal).coerceAtLeast(0L)
                        appendLine("  LIVE_SELECTION_TIME | wall_ms=${item.durationMs.reportDuration()} | observed_ms=$observed | progress_ms=${item.streamDetail?.progressMs?.reportDuration() ?: 0L} | valid_output_ms=${item.stabilityEvidence?.validPlayMs?.reportDuration() ?: "-"} | interruption_ms=${item.interruptionElapsedMs.reportDuration()} | terminal_idle_ms=$terminal | other_unobserved_ms=$other")
                    }
                    if (item.runtimeRetryRequests > 0 || item.starvationQualifiedSamples > 0 || item.starvationEarlyRequests > 0) {
                        appendLine("  LIVE_RUNTIME_RECOVERY | requested=${item.runtimeRetryRequests} | starvation_qualified=${item.starvationQualifiedSamples} | starvation_early=${item.starvationEarlyRequests}")
                    }
                    item.allocatorLifecycle?.takeIf { it.starts > 0 || it.resets > 0 }?.let { a ->
                        appendLine("  LIVE_ALLOCATOR_LIFECYCLE | starts=${a.starts} | first_last=${a.firstLoadLastBytes ?: "-"} | first_max=${a.firstLoadMaxBytes ?: "-"} | resets=${a.resets} | before_last=${a.beforeLastBytes ?: "-"} | after_last=${a.afterLastBytes ?: "-"} | after_max=${a.afterMaxBytes ?: "-"} | after_nonzero=${a.afterNonzero}")
                    }
                    item.preferences?.let { settings ->
                        appendLine("  LIVE_SELECTION_SETTINGS | format=${settings.format} | buffer=${settings.buffer} | fallback=${settings.canFallback} | reconnect=${settings.reconnect}")
                    }
                    item.formatDetail?.let { f ->
                        appendLine("  LIVE_FORMAT_CAPABILITIES | allowed=${f.capabilities}")
                        appendLine("  LIVE_FORMAT_SELECTION | original=${f.original} | initial=${f.initial} | current=${f.current} | reason=${f.reason} | mixed=${f.mixed}")
                        appendLine("  LIVE_FORMAT_FALLBACK | switches=${f.switches} | eligible_errors=${f.eligibleErrors} | pending=${f.pending ?: "-"} | blocker=${f.blocker}")
                        appendLine("  LIVE_FORMAT_MEMORY | learned_queued=${f.learned}")
                        val h = item.hlsDetail
                        appendLine("  LIVE_FORMAT_VALIDATION | output_confirmed=${item.formatOutputConfirmed} | hls_manifest=${h?.confirmed ?: false} | hls_live=${h?.live ?: false} | hls_media_completed=${h?.mediaLoads ?: 0}")
                    }
                    appendLine("  LIVE_BUFFER_INTEGRITY_GUARD | correlated_onsets=${item.integrityCorrelatedOnsets} | correlation_max_ms=${item.integrityCorrelationMaxMs} | qualified_samples=${item.integrityQualifiedSamples} | early_requests=${item.integrityEarlyRequests}")
                    if (item.watchdogBlockers.isNotEmpty()) {
                        appendLine("  LIVE_WATCHDOG_BLOCKER | " + item.watchdogBlockers.entries.joinToString(" | ") { "${it.key}=${it.value}" })
                    }
                    item.stability?.let { stable ->
                        appendLine("  LIVE_OUTPUT_PROBE | cleared=${stable.clearedSuspects.coerceIn(0, 1_000_000)} | confirmed=${stable.confirmedOutputStalls.coerceIn(0, 1_000_000)}")
                        appendLine("  LIVE_BUFFER_LEVEL | n=${stable.bufferSamples.coerceIn(0, 1_000_000)} | min_ms=${stable.bufferMinMs?.reportDuration() ?: "-"}" +
                            " | last_ms=${stable.bufferLastMs?.reportDuration() ?: "-"} | max_ms=${stable.bufferMaxMs?.reportDuration() ?: "-"}")
                        appendLine("  LIVE_TRANSFER_LAST_ATTEMPT | bytes=${stable.transferBytes.coerceIn(0L, 1_000_000_000_000L)} | active_ms=${stable.transferActiveMs.reportDuration()}" +
                            " | active_kbps=${stable.activeTransferKbps?.coerceIn(0L, 1_000_000L) ?: "-"} | declared_kbps=${stable.declaredBitrateKbps?.takeIf { it in 1..1_000_000 } ?: "-"}")
                    }
                    item.stabilityEvidence?.let { e ->
                        appendLine("  LIVE_STABILITY_OBSERVATION | caption_tap=${e.captionTap} | valid_play_ms=${e.validPlayMs}" +
                            " | low_buffer=${e.lowBuffer} | output_with_buffer=${e.outputWithBuffer} | offline=${e.offline}" +
                            " | access=${e.access} | rate_limit=${e.rateLimited} | http5xx=${e.server5xx} | ambiguous=${e.ambiguous}")
                    }
                    item.stabilityMemory?.let { m ->
                        appendLine("  LIVE_STABILITY_MEMORY | status=${m.status} | prior_score=${m.priorScore ?: "-"}" +
                            " | score=${m.score ?: "-"} | recommend=${m.recommendation}" +
                            " | provider_5xx_channels=${m.provider5xxChannels} | recent_offline=${m.recentOffline}")
                    }
                    item.bufferDecision?.let { decision ->
                        val profile = decision.effective
                        appendLine("  LIVE_BUFFER_PROFILE | prior_score=${decision.priorScore ?: "-"}" +
                            " | requested=${decision.requested} | initial=${decision.initial} | effective=$profile | reason=${decision.reason}" +
                            " | downgraded=${decision.downgraded} | resource_blocker=${decision.resourceBlocker ?: "-"} | start_ms=${profile.startMs}" +
                            " | min_ms=${profile.minMs} | max_ms=${profile.maxMs}" +
                            " | resume_ms=${profile.resumeMs}/${profile.repeatMs}/${profile.frequentMs} | target_mib=24")
                    }
                    item.streamDetail?.let { d ->
                        appendLine("  LIVE_STREAM_FORMAT | hint=${d.format}")
                        d.transport?.let { t ->
                            appendLine("  LIVE_DATA_GAP | n=${t.gapCount} | total_ms=${t.gapTotalMs} | max_ms=${t.gapMaxMs} | open_ms=${t.openGapMs} | body_active=${t.bodyActive}")
                            appendLine("  LIVE_HTTP_HEADERS | n=${t.headersCount} | max_ms=${t.headersMaxMs} | no_headers=${t.noHeadersCount} | no_headers_max_ms=${t.noHeadersMaxMs} | after_headers_n=${t.afterHeadersCount} | after_headers_max_ms=${t.afterHeadersMaxMs}")
                        }
                        appendLine("  LIVE_TIMELINE_INTEGRITY | suspect_n=${d.suspiciousBufferSamples} | raw_suspect_max_ms=${d.suspiciousBufferMaxMs ?: "-"} | plausible_n=${d.plausibleBufferSamples} | plausible_min_ms=${d.plausibleBufferMinMs ?: "-"} | plausible_max_ms=${d.plausibleBufferMaxMs ?: "-"} | load_suspect_n=${d.suspiciousLoadSamples} | load_suspect_max_ms=${d.suspiciousLoadMaxMs ?: "-"} | load_suspect_stopped=${d.suspiciousLoadStoppedSamples} | position_jumps=${d.positionJumpSamples} | position_jump_max_ms=${d.positionJumpMaxMs}")
                        d.transport?.let { t ->
                            appendLine("  LIVE_READ_DEMAND | finished_last=${t.finishedReads} | slow_last=${t.slowReads} | max_ms_last=${t.readMaxMs} | pending_last=${t.pendingReads} | pending_ms_last=${t.pendingReadMs} | idle_gap_samples=${d.idleBodyGapSamples} | pending_samples=${d.pendingReadSamples} | blocked_samples=${d.blockedReadSamples}")
                        }
                        appendLine("  LIVE_ERROR_CLASS | content=${d.contentErrors} | source_ended=${d.sourceEnds} | behind_window=${d.windowErrors}")
                        appendLine("  LIVE_ACTIVE_PLAY_TIME | samples=${d.samples} | observed_ms=${d.observedMs} | progress_ms=${d.progressMs} | last_sample_offset_ms=${d.lastSampleOffsetMs ?: "-"}")
                        appendLine("  LIVE_BUFFER_DRAIN | n=${d.drainSamples} | max_drop_ms=${d.maxDrainMs} | max_rate_ms_s=${d.maxDrainRateMsPerSec}")
                        appendLine("  LIVE_BUFFER_ALLOCATED | n=${d.allocationSamples} | last_bytes=${d.allocatedLastBytes ?: "-"} | peak_sample_bytes=${d.allocatedPeakBytes ?: "-"} | at_target_samples=${d.atTargetSamples}")
                        appendLine("  LIVE_LOADING_STATE | loading_samples=${d.loadingSamples} | buffering_samples=${d.bufferingSamples} | low_loading=${d.lowLoadingSamples} | low_idle=${d.lowIdleSamples} | load_requested=${d.loadRequestedSamples} | load_stopped_low=${d.loadStoppedLowSamples}")
                        appendLine("  LIVE_BUFFERING_CONTEXT | n=${d.bufferOnsets} | low=${d.onsetLowBuffer} | active_body=${d.onsetActiveBody} | body_gap=${d.onsetBodyGap} | loading=${d.onsetLoading} | unknown_loading=${d.onsetUnknownLoading} | at_target=${d.onsetAtTarget} | load_stopped=${d.onsetLoadStopped} | unknown_alloc=${d.onsetUnknownAlloc}")
                        appendLine("  LIVE_RECOVERY_DECISION | last_phase=${d.lastRecoveryPhase} | scheduled=${d.scheduled} | connecting=${d.connecting} | waiting_network=${d.waitingNetwork} | failed=${d.failed} | watchdog=${d.watchdogErrors} | network_timeout=${d.networkTimeoutErrors} | nonretryable=${d.nonRetryableErrors} | stable_resets=${d.stableResets} | window_priority=${d.windowPriorityRequests} | read_stall_early=${d.earlyWatchdogs}")
                    }
                    item.hlsDetail?.takeIf { it.confirmed || item.streamDetail?.format?.name == "HLS" }?.let { h ->
                        appendLine("  LIVE_HLS_TIMELINE | confirmed=${h.confirmed} | live=${h.live} | seekable=${h.seekable} | window_ms=${h.windowMs ?: "-"} | default_ms=${h.defaultPositionMs ?: "-"} | segment_target_ms=${h.targetSegmentMs ?: "-"} | segments=${h.segmentCount}")
                        appendLine("  LIVE_EDGE_OFFSET | decision=${h.reason} | extra_requested_ms=${h.extraMs} | seek_ms=${h.seekPositionMs ?: "-"} | n=${h.offsetSamples} | min_ms=${h.offsetMinMs ?: "-"} | last_ms=${h.offsetLastMs ?: "-"} | max_ms=${h.offsetMaxMs ?: "-"}")
                        appendLine("  LIVE_WINDOW_DISTANCE | n=${h.windowDistanceSamples} | min_ms=${h.windowDistanceMinMs ?: "-"} | last_ms=${h.windowDistanceLastMs ?: "-"} | max_ms=${h.windowDistanceMaxMs ?: "-"} | buffering_min_ms=${h.bufferingWindowDistanceMinMs ?: "-"} | evaluations=${h.decisionEvaluations} | deferred=${h.decisionDeferred}")
                        appendLine("  LIVE_HLS_PLAYLIST_REFRESH | updates=${h.timelineUpdates} | advances=${h.playlistAdvances} | advance_max_ms=${h.playlistAdvanceMaxMs} | loads=${h.manifestLoads} | load_max_ms=${h.manifestMaxMs} | errors=${h.manifestErrors} | cancelled=${h.manifestCancelled} | unsuccessful_max_ms=${h.manifestUnsuccessfulMaxMs}")
                        appendLine("  LIVE_HLS_SEGMENT_INTERVAL | loads=${h.mediaLoads} | load_max_ms=${h.mediaMaxMs} | completion_interval_max_ms=${h.mediaIntervalMaxMs} | idle_max_ms=${h.mediaIdleMaxMs}")
                        appendLine("  LIVE_HLS_LOAD_WAIT | buffering_n=${h.bufferingSamples} | since_media_max_ms=${h.bufferingSinceMediaMaxMs ?: "-"} | offset_min_ms=${h.bufferingOffsetMinMs ?: "-"}")
                    }
                    item.interruptions.take(detailLimit).forEachIndexed { number, incident ->
                        appendInterruption(incident, "  ${number + 1}. ")
                    }
                }
                appendLine()
            }
            if (captionMeasurements.isNotEmpty()) {
                appendLine("Caption diagnostics / Spracherkennungsdiagnose (current session)")
                captionMeasurements.forEach { appendLine(it) }
                appendLine()
            }
            appendLine(text.checks())
            checks.take(12).forEach { check ->
                append("${text.area(check.area)}: ${text.status(check.status)} — ${text.issue(check.issue)}")
                check.httpStatus?.takeIf { it in 100..599 }?.let { append(" | HTTP $it") }
                check.count?.takeIf { it in 0..20_000 }?.let { append(" | count=$it") }
                appendLine(" | ${check.elapsedMs.coerceIn(0,120_000)} ms")
            }
            if (checks.isEmpty()) appendLine(text.idle())
            appendLine(text.categoryNote());appendLine();appendLine(text.events())
            val retainedEvents = events.size.coerceAtMost(DiagnosticJournal.LIMIT)
            if (retainedEvents > eventLimit) appendLine("SESSION_EVENTS_SHOWN | retained=$retainedEvents | shown=$eventLimit")
            events.take(eventLimit).forEach { event ->
                val scope = when { event.sourceKey == null -> text.app();event.sourceKey == active -> text.current();else -> text.other() }
                val time = event.timeMs.reportTime()
                appendLine("$time | $scope | ${text.area(event.area)} | ${text.issue(event.issue)} | ${DiagnosticSummary.technical(event)}")
            }
            if (events.isEmpty()) appendLine(text.noEvents())
        }
        var result = currentReport(LivePlaybackHealthSession.MAX_INTERRUPTION_DETAILS)
        for (limit in listOf(3, 1, 0)) {
            if (result.utf8Size() <= MAX_BYTES) break
            result = currentReport(limit)
        }
        for (limit in listOf(8, 4, 0)) {
            if (result.utf8Size() <= MAX_BYTES) break
            result = currentReport(0, limit)
        }
        // Keep all measured rows when possible: shorten prose before dropping older events.
        if (result.utf8Size() > MAX_BYTES) result = currentReport(0, 0, compactNotes = true)
        for (limit in listOf(32, 16, 8, 0)) {
            if (result.utf8Size() <= MAX_BYTES) break
            result = currentReport(0, 0, limit, compactNotes = true)
        }
        val availableBytes = MAX_BYTES - result.utf8Size()
        if (availableBytes < 0) {
            // Defensive only: if a future unbounded section grows, never fail report export.
            val note = text.text("اختُصر التقرير بسبب تجاوز الحجم الأقصى.",
                "Report shortened because it exceeded the maximum size.",
                "Bericht wegen Überschreitung der Maximalgröße gekürzt.") + "\n"
            return buildString {
                var remaining = MAX_BYTES - note.utf8Size()
                for (line in result.lineSequence()) {
                    val size = line.utf8Size() + 1
                    if (size > remaining) break
                    appendLine(line); remaining -= size
                }
                append(note)
            }
        }
        return result + savedInterruptions(snapshot.savedLiveInterruptions, text, availableBytes)
    }

    private fun savedInterruptions(
        entries: List<LivePlaybackHistoryEntry>,
        text: DiagnosticText,
        availableBytes: Int
    ): String {
        if (entries.isEmpty()) return ""
        val heading = buildString {
            appendLine()
            appendLine(text.text("انقطاعات Live TV المحفوظة",
                "Saved live TV interruptions", "Gespeicherte Live-TV-Unterbrechungen"))
            appendLine(text.text(
                "حتى ${LivePlaybackHistoryEntry.LIMIT} انقطاعًا عبر جلسات التطبيق بحسب المساحة المتاحة، والأحدث أولًا. يعرض ACTIVE آخر حالة مسجلة لانقطاع لم يكتمل استرجاعه.",
                "Up to ${LivePlaybackHistoryEntry.LIMIT} interruptions across app sessions as space permits, newest first. ACTIVE describes the last recorded state of an unfinished interruption.",
                "Bis zu ${LivePlaybackHistoryEntry.LIMIT} Unterbrechungen über mehrere App-Sitzungen, je nach Platz, neueste zuerst. ACTIVE zeigt den zuletzt erfassten Zustand einer noch offenen Unterbrechung."
            ))
        }
        var remaining = availableBytes - heading.utf8Size()
        val rows = buildString {
            for ((index, entry) in entries.take(LivePlaybackHistoryEntry.LIMIT).withIndex()) {
                val timeLabel = if (entry.interruption.outcome == LivePlaybackInterruptionOutcome.RECOVERED) {
                    "recoveredAt"
                } else {
                    "observedAt"
                }
                val row = buildString {
                    appendLine("#${index + 1} | startedAt=${entry.startedAtMs.reportTime()}" +
                        " | $timeLabel=${entry.observedAtMs.reportTime()} | trigger=${entry.trigger.name}" +
                        " | phase=${entry.phase.name} | httpOpened=${entry.httpOpened}")
                    appendInterruption(entry.interruption, "  ")
                }
                val bytes = row.utf8Size()
                if (bytes > remaining) break
                append(row)
                remaining -= bytes
            }
        }
        return if (rows.isEmpty()) "" else heading + rows
    }

    private fun StringBuilder.appendInterruption(incident: LivePlaybackInterruption, prefix: String) {
        appendLine("$prefix${incident.outcome.name}" +
            " | gap=${incident.durationMs.reportDuration()} ms" +
            " | networkWait=${incident.networkWaitMs.reportDuration()} ms" +
            " | retryAfterWait=${incident.retryAfterWaitMs.reportDuration()} ms" +
            " | retryDelay=${incident.retryDelayMs.reportDuration()} ms" +
            " | connecting=${incident.connectingMs.reportDuration()} ms" +
            " | loading=${incident.loadingMs.reportDuration()} ms" +
            " | attempts=${incident.attempts.coerceIn(0, 1_000_000)}" +
            " | errors=${incident.errorCount.coerceIn(0, 1_000_000)}")
        incident.errors.take(LivePlaybackHealthSession.MAX_ERROR_DETAILS).forEach { entry ->
            val error = entry.error
            val code = error.code.takeIf { it in -1_000_000..1_000_000 }?.toString() ?: "-"
            val http = error.httpStatus?.takeIf { it in 100..599 }?.toString() ?: "-"
            appendLine("    at=${entry.offsetMs.reportDuration()} ms | stage=${entry.stage.name}" +
                " | attempt=${entry.attempt.coerceIn(0, 1_000_000)} | origin=${error.origin.name}" +
                " | code=$code | HTTP=$http | retryable=${error.retryable}")
        }
    }

    private fun Long.reportTime(): Instant = Instant.ofEpochMilli(coerceIn(0, 4_102_444_800_000L))
    private fun Long.reportDuration(): Long = coerceIn(0L, LivePlaybackHealthSession.MAX_DURATION_MS)
    private fun String.utf8Size(): Int = toByteArray(Charsets.UTF_8).size
}
