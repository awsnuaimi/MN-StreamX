package mnstudio.apps.mnstreamx.data.caption.root

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.AtomicFile
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import mnstudio.apps.mnstreamx.data.caption.direct.DirectLabPolicy
import mnstudio.apps.mnstreamx.diagnostics.DiagnosticSharing
import mnstudio.apps.mnstreamx.domain.caption.CaptionStorageCoordinator
import mnstudio.apps.mnstreamx.domain.caption.ResidentActivationReason
import mnstudio.apps.mnstreamx.BuildConfig
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** One run per isolated process so native high-water marks cannot contaminate the next mode. */
class RootCaptionLabActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val sampler = Executors.newSingleThreadScheduledExecutor()
    private val choices = mutableListOf<Button>()
    private val liveChoices = mutableListOf<Button>()
    private lateinit var status: TextView
    private lateinit var timingResult: TextView
    private lateinit var shareButton: Button
    private lateinit var closeButton: Button
    private var busy = false
    private var ran = false
    private var pickingWav = false
    private var data: JSONObject? = null
    private var guard: RootLabGuard? = null
    private var screen: RootEnduranceScreen? = null
    private val root by lazy { noBackupFilesDir.resolve("root-caption-lab") }
    private val report by lazy { AtomicFile(root.resolve("latest.json")) }
    private val tree by lazy { CaptionStorageCoordinator(noBackupFilesDir.resolve("caption-models.lock")) }
    private val timeout = Runnable { terminate("deadline") }
    private val marker by lazy { AtomicFile(root.resolve("stopped.txt")) }
    private fun readReport(): JSONObject {
        val value = JSONObject(String(report.readFully(), Charsets.UTF_8))
        if (marker.baseFile.isFile) value.put("status", "stopped").put("stop_reason", String(marker.readFully(), Charsets.UTF_8))
        if (value.optString("status") == "running") value.put("status", "stopped").put("stop_reason", "previous-process-ended")
        return value
    }
    private fun ensureProcess() {
        check(android.app.Application.getProcessName() == "$packageName:caption_root_lab") { "isolated-process-required" }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); ensureProcess()
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 24, 32, 24) }
        val scroll = ScrollView(this).apply { addView(column) }; setContentView(scroll)
        status = TextView(this).apply { textSize = 19f; text = "Neuer Untertitelkern – isolierter Versuch\nZuerst vorbereiten. Für jeden Test diese Seite schließen und erneut öffnen. Während aller isolierten Tests keine Live-Wiedergabe starten.\nTests 1–4 und 8: 384 MiB RSS. Tests 5 und 9–11 sowie der freiwillige Live-Test: 448 MiB RSS und 352 MiB PSS. Der Live-Test bleibt bis zur ausdrücklichen Aktivierung aus." }
        column.addView(status)
        for ((label, mode) in listOf("1. Gemeinsamen Gewichtsspeicher vorbereiten" to "prepare",
            "2. Seriellen Vergleich testen" to "serial-control", "3. Neuen Übersetzungskern testen" to "resident-control",
            "4. Kontinuierliche Sprache + Übersetzung testen" to "continuous-speech",
            "5. Sprache + Übersetzung · RSS/PSS-Test" to RootLabMemoryProfile.BUDGETED_MODE)) {
            val button = Button(this).apply { text = label; setOnClickListener { start(mode) } }
            choices += button; column.addView(button)
        }
        val help = TextView(this).apply {
            text = "Nach bestandenem Test 5: einmaligen Live-Test aktivieren, diese Seite schließen und polnische Untertitel → Arabisch neu starten. Danach dieselbe Sendung 5–10 Minuten mit Video prüfen und den normalen Diagnosebericht teilen. Die Aktivierung gilt für einen Untertitelstart; danach gilt wieder der serielle Betrieb. Bei Speicher- oder Zeitüberschreitung endet der Test. Er garantiert weder genaue Übersetzungen noch Sprechertrennung."
        }
        column.addView(help)
        for ((label, enable) in listOf("6. Einmaligen kontinuierlichen Live-Test aktivieren" to true,
            "7. Live-Test deaktivieren (serieller Betrieb)" to false)) {
            val button = Button(this).apply {
                text = label
                setOnClickListener {
                    if (!busy) try {
                        val gate = ResidentLiveGate(root, BuildConfig.VERSION_CODE.toLong())
                        if (enable) gate.enable() else gate.disable()
                        status.append(if (enable) "\nLive-Test aktiviert. Untertitel neu starten." else
                            "\nLive-Test deaktiviert. Untertitel neu starten.")
                    } catch (e: ResidentActivationException) {
                        status.append("\nLive-Test nicht aktiviert: ${activationHint(e.reason)}")
                    } catch (_: Exception) {
                        status.append("\nAktivierung nicht möglich: zuerst vorbereiten, Vergleich und Test 5 erfolgreich abschließen.")
                    }
                }
            }
            liveChoices += button; column.addView(button)
        }
        column.addView(TextView(this).apply {
            text = "Experiment mit zwei Rechenthreads nur für die Übersetzung: zuerst Test 8 gegen den gespeicherten seriellen Vergleich (Test 2), danach Test 9 in einem neuen Prozess. Vosk, Audio, Modelle und Speichergrenzen bleiben gleich. Tests 8–11 ersetzen Tests 3 und 5 nicht und schalten den Live-Test nicht frei."
        })
        for ((label, mode) in listOf(
            "8. Übersetzung mit zwei Threads vergleichen" to RootLabThreadPolicy.CONTROL_MODE,
            "9. Sprache + Übersetzung mit zwei MT-Threads testen" to RootLabThreadPolicy.CONTINUOUS_MODE)) {
            val button = Button(this).apply { text = label; setOnClickListener { start(mode) } }
            choices += button; column.addView(button)
        }
        column.addView(TextView(this).apply {
            text = "Test 10: gleiche Audio- und Übersetzungsarbeit wie Test 9. Normale Prüfungen dürfen eine erfolgreiche Speicheraufnahme bis 250 ms wiederverwenden; PSS höchstens 500 ms alt. Periodische Prüfungen bleiben aktiv, Zulassungen und Stufenprüfungen lesen neu. PSS wird früher angefragt; zusätzliche Messarbeit kann CPU kosten. Kein Live-Test."
        })
        val probeButton = Button(this).apply {
            text = "10. Zwei MT-Threads mit gebündelten Speicherprüfungen testen"
            setOnClickListener { start(RootLabProbePolicy.MODE) }
        }
        choices += probeButton; column.addView(probeButton)
        column.addView(TextView(this).apply {
            text = "Test 11: Die feste synthetische Audio-Probe einmal erkennen, danach dieselben erkannten Texte je dreimal mit einem und zwei Übersetzungsthreads prüfen. Auch abgelehnte Texte stehen im Bericht; nur synthetische Texte, keine Live-Aufnahme. Vergleicht gleiche Ergebnisse, nicht deren sprachliche Richtigkeit. Kann etwa 1–2 Minuten dauern. Kein Geschwindigkeitstest und keine Live-Freigabe. Der gespeicherte Vergleich aus Test 8 wird weiterverwendet."
        })
        val replayButton = Button(this).apply {
            text = "11. Gleiche erkannten Texte mit 1/2 MT-Threads prüfen"
            setOnClickListener { start(RootLabReplayPolicy.MODE) }
        }
        choices += replayButton; column.addView(replayButton)
        column.addView(TextView(this).apply {
            text = "Test 12: Erst Test 2 mit dieser App-Version erneut ausführen und den Gewichtsspeicher (Test 1) vorbereiten. Lädt jeweils nur einen Graphen aus dem gemeinsamen Speicher. Vergleicht dieselben festen Texte mit Test 2. 384 MiB RSS, ein MT-Thread. Bei bestandenem, schnellerem oder gleich schnellem Vergleich und geprüftem Speicher wird dieser serielle Kandidat beim nächsten Untertitelstart verwendet. Kein Nachweis für Live-Sicherheit. Während des Tests keine Wiedergabe starten."
        })
        val sharedSerialButton = Button(this).apply {
            text = "12. Seriellen Kern mit gemeinsamen Gewichten vergleichen"
            setOnClickListener { start("serial-shared-control") }
        }
        choices += sharedSerialButton; column.addView(sharedSerialButton)
        column.addView(TextView(this).apply {
            text = "Tests 13–15: Nach Test 2 und 12 derselben App-Version. Jeweils neu öffnen. Gleiche Texte und gemeinsamer Speicher, 2/3/4 MT-Threads, 384 MiB RSS. Keine Wiedergabe. Test 13 kann den seriellen Zwei-Thread-Kandidaten für einen ressourcengesteuerten Live-Versuch qualifizieren. Bei knappen Ressourcen bleibt ein Thread aktiv. Tests 14–15 bleiben rein experimentell."
        })
        for (threads in 2..4) {
            val button = Button(this).apply {
                text = "${11 + threads}. Seriellen gemeinsamen Kern mit $threads MT-Threads testen"
                setOnClickListener { start("${SerialSharedPolicy.MODE}-${threads}t") }
            }
            choices += button; column.addView(button)
        }
        column.addView(TextView(this).apply {
            text = "Tests 16–18: kontinuierliche synthetische Sprachprobe, 384 MiB RSS, keine Live-Freigabe. Erst Test 2 und 8 derselben Version, dann Test 16. Test 17 vor Test 18. Jeweils neu öffnen und Wiedergabe beenden."
        })
        for ((label, mode) in listOf(
            "16. Kontinuierliche Sprache · 2 MT-Threads · 384 MiB" to RootLabThreadPolicy.STANDARD_TWO,
            "17. Residenten Textvergleich mit 3 MT-Threads testen" to RootLabThreadPolicy.CONTROL_THREE,
            "18. Kontinuierliche Sprache · 3 MT-Threads · 384 MiB" to RootLabThreadPolicy.STANDARD_THREE)) {
            val button = Button(this).apply { text = label; setOnClickListener { start(mode) } }
            choices += button; column.addView(button)
        }
        column.addView(TextView(this).apply {
            text = "Tests 19–25: Dauertest mit zwei MT-Threads, 384 MiB RSS, keine Live-Freigabe. Erst Test 2 und 8 derselben Version. Synthetische Probe wird wiederholt; Echtzeitmodus liefert 100-ms-Blöcke zeitgesteuert. Test 24: lokale WAV-Datei (PCM16, mono, 16 kHz, 60–300 Sekunden). Nur eigene oder freigegebene Audiodateien auswählen; erkannte Texte können im geteilten Bericht stehen. Test 25 bricht absichtlich nach 12 Sekunden verarbeiteter Probe ab; Bericht muss die Freigabe der Besitzer bestätigen. Kein Video."
        })
        val enduranceLabels = listOf("60 s · maximale Geschwindigkeit", "180 s · maximale Geschwindigkeit",
            "300 s · maximale Geschwindigkeit", "60 s · Echtzeit-Zufuhr", "300 s · Echtzeit-Zufuhr",
            "Eigene WAV-Datei · Echtzeit-Zufuhr", "Kontrollierter Abbruch · 12 s")
        RootEndurancePolicy.plans.forEachIndexed { index, plan ->
            val button = Button(this).apply {
                text = "${19 + index}. Dauertest · ${enduranceLabels[index]}"
                setOnClickListener { if (plan.natural) chooseWav() else start(plan.mode) }
            }
            choices += button; column.addView(button)
        }
        column.addView(TextView(this).apply {
            text = "Test 26 prüft Polnisch → Arabisch. Zuerst 2, 8, 21, 23 und 25 mit dieser Version abschließen. Einmalige Aktivierung für 10 Minuten.\n\nSeite schließen und beim gewünschten Sender Vosk auf Arabisch starten oder „Erzeugung erneut versuchen“ wählen. Beim Hinweis „Warten auf Sender-Audio“ auf diesem Sender bleiben. Tonprüfung 5 Sekunden, maximal 12 Sekunden Wartezeit. Bei Abbruch während der Prüfung erneut starten.\n\nNach dem Laden bis zu 5 Minuten, 2 MT-Threads, 384 MiB RSS, 352 MiB PSS. Sprechpausen bevorzugt, Ergebnisanforderung nach etwa 6 Sekunden PCM. Keine Aufnahme. Bei kontrolliertem Ende serieller Betrieb, sofern Ressourcen ausreichen. Danach normalen Fehlerdiagnosebericht teilen."
        })
        val validationButton = Button(this).apply {
            text = "26. Live-Audiotest · 5 Minuten · 2 MT-Threads aktivieren"
            setOnClickListener {
                if (!busy) {
                    val gate = ResidentLiveGate(root, BuildConfig.VERSION_CODE.toLong())
                    try {
                        gate.enableValidation()
                        status.append("\nLive-Audiotest aktiviert. Seite schließen. Erst beim gewünschten Sender Vosk auf Arabisch starten oder „Erzeugung erneut versuchen“ wählen. Während des Tests den Sender nicht wechseln.")
                    } catch (e: ResidentActivationException) {
                        status.append("\nLive-Audiotest nicht aktiviert: ${activationHint(e.reason)}")
                    } catch (_: Exception) { status.append("\nAktivierung nicht möglich.") }
                }
            }
        }
        liveChoices += validationButton; column.addView(validationButton)
        timingResult = TextView(this).apply { textSize = 19f; visibility = View.GONE }
        column.addView(timingResult)
        shareButton = Button(this).apply { text = "Bericht teilen"; setOnClickListener { share() } }
        column.addView(shareButton)
        closeButton = Button(this).apply { text = "Schließen / Versuch abbrechen"; setOnClickListener { terminate("cancelled") } }
        column.addView(closeButton)
        choices.first().requestFocus()
        if (report.baseFile.isFile) runCatching { readReport() }.getOrNull()?.let { old ->
            status.append("\nLetzter Versuch: ${old.optString("mode")} · ${old.optString("status")} · ${old.optString("stop_reason")}")
        }
    }
    private fun activationHint(reason: ResidentActivationReason): String = when (reason) {
        ResidentActivationReason.RESIDENT_CONTROL_MISSING, ResidentActivationReason.RESIDENT_CONTROL_INVALID,
        ResidentActivationReason.PARITY -> "Test 3 muss auf diesem Gerät erfolgreich sein."
        ResidentActivationReason.BUDGETED_CONTROL_MISSING, ResidentActivationReason.BUDGETED_CONTROL_INVALID ->
            "Test 5 muss auf diesem Gerät erfolgreich sein."
        ResidentActivationReason.INPUT -> "Test 5 hat keine vollständige, lückenlose Audioverarbeitung bestätigt."
        ResidentActivationReason.TRANSLATION -> "Test 5 hat nicht alle Übersetzungen erfolgreich abgeschlossen."
        ResidentActivationReason.SPEED -> "Test 5 erfüllt das erforderliche Verarbeitungstempo nicht."
        ResidentActivationReason.MEMORY -> "Test 5 hat das Speicherbudget überschritten."
        ResidentActivationReason.SHARED_STORE -> "Gemeinsamen Gewichtsspeicher mit Test 1 vorbereiten."
        ResidentActivationReason.IO -> "Aktivierung konnte nicht gespeichert werden."
        ResidentActivationReason.VALIDATION_CONTROLS -> "Tests 2 und 8 derselben App-Version zuerst erfolgreich abschließen."
        ResidentActivationReason.VALIDATION_ENDURANCE -> "Tests 21 und 23 derselben App-Version müssen Audio-, Tempo- und Speicherbedingungen erfüllen."
        ResidentActivationReason.VALIDATION_ABORT -> "Test 25 derselben App-Version muss den kontrollierten Abbruch und die Freigabe bestätigen."
        ResidentActivationReason.NONE -> "Aktivierung erneut prüfen."
    }
    private fun save() {
        val value = data ?: return
        synchronized(value) {
            check(root.isDirectory || root.mkdirs())
            val stream = report.startWrite()
            try {
                // Interim endurance checkpoints are written under the probe lock. Avoid pretty
                // printing them every five seconds. The shared report is always formatted.
                val compact = value.optString("status") == "running" &&
                    RootEndurancePolicy.plan(value.optString("mode")) != null
                val json = if (compact) value.toString() else value.toString(2)
                stream.write(json.toByteArray(Charsets.UTF_8))
                report.finishWrite(stream)
            }
            catch (e: Throwable) { report.failWrite(stream); throw e }
        }
    }
    @Suppress("DEPRECATION")
    private fun chooseWav() {
        if (busy || ran || pickingWav) return
        pickingWav = true
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "audio/*"
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, 383)
        } catch (_: Exception) {
            pickingWav = false; status.append("\nKein Dateiauswahldienst verfügbar.")
        }
    }
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 383) return
        pickingWav = false
        if (resultCode == RESULT_OK) data?.data?.let { start("endurance-natural-wav", it) }
    }
    private fun start(mode: String, wav: Uri? = null) {
        if (busy || ran || pickingWav) return
        if (!started.compareAndSet(false, true)) { status.append("\nBitte schließen und erneut öffnen."); return }
        busy = true; ran = true; choices.forEach { it.isEnabled = false }; liveChoices.forEach { it.isEnabled = false }
        shareButton.isEnabled = false; closeButton.requestFocus()
        status.text = "Versuch läuft: $mode\nBitte warten. Schließen beendet nur diesen Versuchsprozess."
        val limits = RootLabMemoryProfile.forMode(mode)
        data = JSONObject().put("schema", 1).put("kind", "root-caption-lab").put("mode", mode)
            .put("revision", DirectLabPolicy.REVISION).put("status", "running")
            .put("build_code", BuildConfig.VERSION_CODE.toLong())
            .put("rss_limit_kib", limits.rssKiB).put("memory_profile", limits.name)
            .put("playback_tested", false).put("live_audio_tested", false)
            .put("weights_changed", false).put("fresh_process", true)
        limits.pssKiB?.let { data!!.put("pss_limit_kib", it) }
        val runScreen = RootEndurancePolicy.plan(mode)?.let {
            status.append("\nDer Test fordert einen eingeschalteten Bildschirm an, solange diese Seite sichtbar ist.")
            RootEnduranceScreen(window.decorView)
        }
        screen = runScreen
        marker.delete()
        save()
        main.postDelayed(timeout, RootEndurancePolicy.watchdogMillis(mode))
        val current = RootLabGuard(this, checkNotNull(data), ::save); guard = current
        val sampling = sampler.scheduleAtFixedRate({ current.poll() }, 100, 100, TimeUnit.MILLISECONDS)
        worker.execute {
            var locked = false
            try {
                check(tree.beginMaintenance()) { "stop-captions-before-testing" }; locked = true
                RootCaptionExperiment(this, noBackupFilesDir.resolve("direct-lab/phase5-model"),
                    root.resolve("shared-v1"), checkNotNull(data), current,
                    wav?.let { uri -> { contentResolver.openInputStream(uri) ?: error("endurance-wav-unavailable") } }).run(mode)
                synchronized(checkNotNull(data)) { data!!.put("status", "completed") }
            } catch (e: Throwable) {
                synchronized(checkNotNull(data)) {
                    data!!.put("status", "stopped").put("stop_reason", RootLabFailure.reason(e))
                }
            } finally {
                sampling.cancel(false)
                // A poll may still be saving the report; guard owns synchronization.
                current.finish(); guard = null
                if (locked) tree.endMaintenance()
                runScreen?.let { checkNotNull(data).put("endurance_screen", it.report()) }
                save()
                // Keep fixed-text controls for automatic parity checking in the next fresh process.
                runCatching {
                    val archive = AtomicFile(root.resolve("$mode.json")); val stream = archive.startWrite()
                    try { stream.write(report.readFully()); archive.finishWrite(stream) }
                    catch (e: Throwable) { archive.failWrite(stream); throw e }
                }
                main.post {
                    main.removeCallbacks(timeout); busy = false
                    releaseScreen()
                    liveChoices.forEach { it.isEnabled = true }
                    shareButton.isEnabled = true
                    val value = checkNotNull(data)
                    val pssText = if (value.has("pss_limit_kib")) "\nPSS: ${value.optLong("peak_sampled_pss_kib") / 1024} MiB / ${value.optLong("pss_limit_kib") / 1024} MiB" else ""
                    val timing = RootEnduranceScreen.summary(value)
                    if (timing.isNotEmpty()) {
                        timingResult.text = timing.trim()
                        timingResult.visibility = View.VISIBLE
                    }
                    status.text = "${value.optString("status")} · ${value.optString("stop_reason")}\nRSS: ${value.optLong("peak_sampled_rss_kib") / 1024} MiB / ${value.optLong("rss_limit_kib") / 1024} MiB$pssText\nInitialisierung: ${value.optLong("initialization_ms")} ms\nÜbersetzung: ${value.optLong("translation_ms")} ms$timing\nBericht teilen, danach schließen und für den nächsten Test erneut öffnen."
                    shareButton.requestFocus()
                }
            }
        }
    }
    private fun share() {
        if (busy || !report.baseFile.isFile) return
        try {
            val directory = File(cacheDir, "diagnostic-reports").apply { mkdirs() }
            val file = directory.resolve("mnstreamx-diagnostics-root.txt")
            file.writeText(readReport().toString(2), Charsets.UTF_8)
            startActivity(DiagnosticSharing(this).intent(file, "Untertitelkern – Versuchsbericht"))
        } catch (_: Exception) { status.append("\nBericht konnte nicht geteilt werden.") }
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) screen?.focusLost()
    }
    private fun releaseScreen() {
        screen?.close()
        screen = null
    }
    private fun terminate(reason: String) {
        ensureProcess()
        releaseScreen()
        if (busy) runCatching {
            // Independent marker: do not wait on a worker/guard lock in a hung native call.
            val stream = marker.startWrite()
            try { stream.write(reason.toByteArray(Charsets.UTF_8)); marker.finishWrite(stream) }
            catch (e: Throwable) { marker.failWrite(stream); throw e }
        }
        finishAndRemoveTask(); Process.killProcess(Process.myPid())
    }
    @Suppress("DEPRECATION")
    override fun onBackPressed() = terminate("cancelled")
    override fun onDestroy() {
        main.removeCallbacks(timeout)
        releaseScreen()
        // Native calls cannot be safely interrupted/released concurrently. Kill only this process.
        if (busy) terminate("cancelled")
        worker.shutdownNow(); sampler.shutdownNow()
        super.onDestroy()
    }
    companion object { private val started = java.util.concurrent.atomic.AtomicBoolean() }
}

/** The visible lab view alone requests an awake screen. No background wake lock or device setting.
 * UI operations stay on the main thread. The worker reads counters only after the experiment. */
internal class RootEnduranceScreen(private val view: View, private val now: () -> Long = SystemClock::elapsedRealtime) {
    private val began = now()
    private val previous = view.keepScreenOn
    private var losses = 0
    private var firstLossMs: Long? = null
    init { view.keepScreenOn = true }
    @Synchronized fun focusLost() {
        if (losses++ == 0) firstLossMs = (now() - began).coerceAtLeast(0)
    }
    @Synchronized fun report(): JSONObject = JSONObject().put("keep_screen_on_requested", true)
        .put("focus_losses", losses).put("first_focus_loss_ms", firstLossMs ?: JSONObject.NULL)
    fun close() { view.keepScreenOn = previous }

    companion object {
        fun summary(report: JSONObject): String {
            if (report.optString("mode") != LiveAudioValidationPolicy.PACED ||
                report.optString("status") != "completed") return ""
            val latency = report.optJSONObject("endurance_metrics")?.optJSONObject("media_end_to_result")
            val p95 = latency?.optLong("p95_ms", -1L) ?: -1L
            if (p95 < 0L) return "\nKeine gültige P95-Messung."
            val limit = LiveAudioValidationPolicy.MEDIA_P95_LIMIT_MS
            val message = if (p95 <= limit) "Zeitgrenze eingehalten" else "Zeitgrenze überschritten"
            return "\nVom Sprachende bis zur Übersetzung (P95) $p95 ms\n$message (max. $limit ms)."
        }
    }
}
