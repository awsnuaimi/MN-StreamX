package mnstudio.apps.mnstreamx.data.caption.direct

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.AtomicFile
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import mnstudio.apps.mnstreamx.diagnostics.DiagnosticSharing
import mnstudio.apps.mnstreamx.BuildConfig
import kotlinx.coroutines.runBlocking
import mnstudio.apps.mnstreamx.domain.caption.CaptionStorageCoordinator
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.util.concurrent.Executors

/** Isolated diagnostics and model maintenance; shares the verified model with live Polish captions. */
class DirectLabActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val folder by lazy { File(noBackupFilesDir, "direct-lab/phase5-model") }
    private val modelLock by lazy { CaptionStorageCoordinator(noBackupFilesDir.resolve("caption-models.lock")) }
    private val report by lazy { AtomicFile(File(noBackupFilesDir, "direct-lab/latest.json")) }
    private lateinit var status: TextView
    private lateinit var statusScroll: ScrollView
    private lateinit var cancelButton: Button
    private lateinit var importButton: Button
    private lateinit var githubButton: Button
    private lateinit var receiveButton: Button
    private lateinit var pickerButton: Button
    private lateinit var externalButton: Button
    private lateinit var localChoices: LinearLayout
    private lateinit var testButton: Button
    private lateinit var hybridButton: Button
    private lateinit var shareButton: Button
    private lateinit var exportButton: Button
    private lateinit var deleteButton: Button
    private var busy = false
    private var testing = false
    private var awaitingStorageAccess = false
    private val watchdog = Runnable {
        // Do not wait on a possibly blocked native call. The last atomic checkpoint survives.
        if (busy) terminateWorker()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun actionButton(label: String, action: () -> Unit): Button = Button(this).apply {
        text = label
        setAllCaps(false)
        textSize = 16f
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        minimumHeight = dp(48)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        isFocusable = true
        isClickable = true
        backgroundTintList = null
        fun surface(fill: Int, stroke: Int): GradientDrawable = GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(8).toFloat()
            setStroke(dp(2), stroke)
        }
        background = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), surface(0xff192332.toInt(), 0xff263449.toInt()))
            addState(intArrayOf(android.R.attr.state_pressed), surface(0xff164e76.toInt(), 0xff93c5fd.toInt()))
            addState(intArrayOf(android.R.attr.state_focused), surface(0xff25476a.toInt(), 0xff60a5fa.toInt()))
            addState(intArrayOf(), surface(0xff263449.toInt(), 0xff37465a.toInt()))
        }
        setTextColor(ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(0xff9caabd.toInt(), Color.WHITE)
        ))
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) }
        setOnClickListener { action() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val backgroundColor = 0xff101827.toInt()
        // The application theme uses a branded launch drawable on older TVs.
        // This screen must always paint an opaque, readable content surface.
        window.setBackgroundDrawable(ColorDrawable(backgroundColor))
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(backgroundColor)
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        root.addView(TextView(this).apply {
            text = "Direktübersetzung testen · PL → AR"
            textSize = 22f
            setTextColor(Color.WHITE)
        })
        root.addView(TextView(this).apply {
            text = "Experimentell · Nur das Modell-ZIP aus Phase 5 verwenden. Keine Wiedergabe während des Tests."
            textSize = 14f
            setTextColor(0xffcbd5e1.toInt())
            setPadding(0, dp(4), 0, dp(8))
        })
        val content = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(content, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        // The action list may scroll, but the status panel and cancel action must not scroll with it.
        val actions = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val actionScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(actions, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        content.addView(actionScroll, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginEnd = dp(12) })
        fun button(label: String, action: () -> Unit): Button = actionButton(label, action).also { actions.addView(it) }
        githubButton = button("GitHub-Dateien · Modell herunterladen") { browseGitHub() }
        importButton = button("Dateimanager (Downloads / USB)") { browseRoots() }
        localChoices = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        actions.addView(localChoices)
        receiveButton = button("Modell vom Handy empfangen (WLAN / LAN)") { receiveModel() }
        externalButton = button("Andere Datei-App öffnen") { pickModel(external = true) }
        pickerButton = button("System-Dateiauswahl (optional)") { pickModel() }
        testButton = button("Test starten · 12 Sätze einzeln + in Dreiergruppen") { startTest() }
        hybridButton = button("Phase 12 · Vosk/ONNX Paralleltest (experimentell)") { startHybridTest() }
        shareButton = button("Bericht teilen") { shareReport() }
        exportButton = button("Bericht speichern (USB/Dateien)") { exportReport() }
        deleteButton = button("Importiertes Modell löschen") {
            if (!busy) {
                execute("Modell wird gelöscht …", isTest = false) {
                    check(!folder.exists() || folder.deleteRecursively()) { "Löschen fehlgeschlagen." }
                    "Modell gelöscht."
                }
            }
        }

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xff1a2638.toInt())
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        content.addView(panel, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        panel.addView(TextView(this).apply {
            text = "Status / Anleitung"
            textSize = 18f
            setTextColor(0xff93c5fd.toInt())
            setPadding(0, 0, 0, dp(8))
        })
        status = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            isFocusable = false
        }
        statusScroll = ScrollView(this).apply {
            isFillViewport = true
            isFocusable = true
            addView(status, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        panel.addView(statusScroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        cancelButton = actionButton("Zurück / Test abbrechen") { if (busy) terminateWorker() else finish() }
        root.addView(cancelButton)
        setContentView(root)
        refresh(readReport()?.let { data ->
            if (data.optString("status") == "running") "Vorheriger Test unterbrochen. Letzter Messpunkt: ${data.optString("stage")}. Bericht teilen."
            else summarize(data)
        } ?: if (folder.exists()) "Modell vorhanden. Test starten." else
            "Noch kein Modell importiert. GitHub-Dateien öffnen, Dateimanager verwenden oder Modell vom Handy empfangen. Erst danach wird der Test freigeschaltet.")
        if (folder.exists()) testButton.requestFocus() else githubButton.requestFocus()
        if (intent.getBooleanExtra(EXTRA_GITHUB_FILES, false) && !folder.exists()) browseGitHub()
    }

    private fun showStatus(message: String) {
        status.text = message
        statusScroll.scrollTo(0, 0)
    }

    private fun refresh(message: String) {
        showStatus(message)
        val canImport = !busy && !folder.exists()
        githubButton.isEnabled = canImport
        importButton.isEnabled = canImport
        receiveButton.isEnabled = canImport
        pickerButton.isEnabled = canImport
        externalButton.isEnabled = canImport
        for (i in 0 until localChoices.childCount) localChoices.getChildAt(i).isEnabled = canImport
        if (folder.exists()) localChoices.removeAllViews()
        testButton.isEnabled = !busy && folder.exists()
        hybridButton.isEnabled = testButton.isEnabled
        deleteButton.isEnabled = !busy && folder.exists()
        shareButton.isEnabled = !busy && report.baseFile.isFile
        exportButton.isEnabled = shareButton.isEnabled
    }

    private fun choice(label: String, action: () -> Unit) {
        localChoices.addView(actionButton(label, action))
    }

    private fun storageHint(): String = when {
        Build.VERSION.SDK_INT < 30 -> "Android 10: Fremde Downloads können gesperrt sein. Handy-Empfang oder andere Datei-App verwenden."
        Environment.isExternalStorageManager() -> "Dateizugriff erlaubt. Private App-Ordner können weiterhin gesperrt sein."
        else -> "Dateizugriff fehlt. Optional 'Dateizugriff erlauben' wählen oder Modell vom Handy empfangen."
    }

    private fun requestStorageAccess() {
        if (busy) return
        if (Build.VERSION.SDK_INT < 30) {
            showStatus(storageHint())
            return
        }
        if (Environment.isExternalStorageManager()) {
            scanLocal()
            return
        }
        showStatus("Optional: Android-Einstellung 'Zugriff auf alle Dateien' für MN StreamX erlauben, danach zurück. Nur zur Auswahl der Modell-ZIP nötig; Handy-Empfang funktioniert ohne diese Freigabe.")
        val intents = listOf(
            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")),
            Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
        )
        for (intent in intents) {
            try {
                awaitingStorageAccess = true
                startActivity(intent)
                return
            } catch (_: android.content.ActivityNotFoundException) {
                awaitingStorageAccess = false
            } catch (_: SecurityException) {
                awaitingStorageAccess = false
            }
        }
        showStatus("Diese TV-Firmware bietet keine Dateizugriffs-Einstellung an. Bitte Modell vom Handy empfangen.")
    }

    override fun onResume() {
        super.onResume()
        if (!awaitingStorageAccess) return
        awaitingStorageAccess = false
        if (Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()) {
            scanLocal()
        } else {
            showStatus("Dateizugriff nicht freigegeben. Andere Datei-App oder Handy-Empfang verwenden.")
        }
    }

    private fun browseGitHub() {
        if (busy || folder.exists()) return
        localChoices.removeAllViews()
        execute("GitHub-Dateien werden gesucht …", isTest = false, timeoutMs = 180_000L) {
            val models = runBlocking { GitHubModelFiles(BuildConfig.UPDATE_REPOSITORY).available() }
            main.post {
                if (!isFinishing && !isDestroyed) {
                    models.forEach { model ->
                        choice("PL → AR · Modell herunterladen · ${model.bytes / DirectLabPolicy.MIB} MiB") {
                            downloadGitHub(model)
                        }
                    }
                    choice("GitHub-Dateien aktualisieren") { browseGitHub() }
                }
            }
            if (models.isEmpty()) "Noch kein Modell veröffentlicht. Einmal den GitHub-Workflow 'Publish Direct Translation Model' starten."
            else "${models.size} kompatible Modell-Datei gefunden. Mit OK herunterladen und installieren. Kein App-Update."
        }
    }

    private fun downloadGitHub(model: GitHubModelAsset) = execute(
        "GitHub-Download startet …", isTest = false, timeoutMs = 20 * 60_000L
    ) {
        val directory = checkNotNull(folder.parentFile)
        var lastUpdate = 0L
        val zip = runBlocking {
            GitHubModelFiles(BuildConfig.UPDATE_REPOSITORY).download(model, directory) { bytes, total ->
                val now = SystemClock.elapsedRealtime()
                if (now - lastUpdate >= 500L || bytes == total) {
                    lastUpdate = now
                    main.post {
                        if (busy && !isFinishing && !isDestroyed) showStatus(
                            "Download: ${bytes * 100 / total}% · ${bytes / DirectLabPolicy.MIB} / ${total / DirectLabPolicy.MIB} MiB"
                        )
                    }
                }
            }
        }
        try {
            installModel(zip.inputStream())
            "Modell verifiziert und installiert. Test starten."
        } finally { zip.delete() }
    }

    private fun browseRoots() {
        if (busy) return
        localChoices.removeAllViews()
        execute("Speicherorte werden ermittelt …", isTest = false) {
            val roots = DirectLabFiles.roots(this)
            main.post {
                if (!isFinishing && !isDestroyed) {
                    if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
                        choice("Dateizugriff erlauben (optional)") { requestStorageAccess() }
                    }
                    roots.forEach { root -> choice(root.label) { browse(root, root.directory) } }
                    choice("Modell automatisch suchen") { scanLocal() }
                    choice("Dateimanager schließen") { closeBrowser() }
                }
            }
            "Speicherort mit OK wählen.\n\n${storageHint()}"
        }
    }

    private fun closeBrowser() {
        localChoices.removeAllViews()
        importButton.requestFocus()
        showStatus("Dateimanager geschlossen. Andere Datei-App oder Handy-Empfang verfügbar.")
    }

    private fun browse(root: DirectLabFiles.Root, directory: File, offset: Int = 0) {
        if (busy) return
        localChoices.removeAllViews()
        execute("Ordner wird geöffnet …", isTest = false) {
            val result = runCatching { DirectLabFiles.page(root.directory, directory, offset) }
            val page = result.getOrNull()
            main.post {
                if (!isFinishing && !isDestroyed) {
                    val parent = directory.parentFile
                    if (directory != root.directory && parent != null && DirectLabFiles.contains(root.directory, parent)) {
                        choice("← Übergeordneter Ordner") { browse(root, parent) }
                    } else choice("← Speicherorte") { browseRoots() }
                    if (page != null) {
                        page.entries.forEach { file ->
                            if (file.isDirectory) choice("Ordner: ${file.name}") { browse(root, file) }
                            else choice("ZIP: ${file.name} · ${file.length() / DirectLabPolicy.MIB} MiB") {
                                importFile(file)
                            }
                        }
                        if (page.offset > 0) choice("← Vorherige Seite") { browse(root, directory, page.offset - DirectLabFiles.PAGE_SIZE) }
                        if (page.offset + page.entries.size < page.total) {
                            choice("Nächste Seite →") { browse(root, directory, page.offset + DirectLabFiles.PAGE_SIZE) }
                        }
                    }
                    if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
                        choice("Dateizugriff erlauben (optional)") { requestStorageAccess() }
                    }
                    choice("Dateimanager schließen") { closeBrowser() }
                }
            }
            val path = directory.path
            when {
                page == null -> "$path\n\n${result.exceptionOrNull()?.message ?: "Ordner nicht lesbar."}\n${storageHint()}"
                page.total == 0 -> "$path\n\nKeine lesbaren Ordner oder ZIP-Dateien. ${storageHint()}\n${zipHint(page)}"
                else -> "$path\n\n${page.offset + 1}–${page.offset + page.entries.size} von ${page.total} Einträgen. Ordner oder ZIP mit OK auswählen.\n${zipHint(page)}"
            }
        }
    }

    private fun zipHint(page: DirectLabFiles.Page): String =
        "ZIP ohne Lesezugriff: ${page.unreadableZips}; ZIP mit ungültiger Größe: ${page.invalidSizeZips}."

    private fun scanLocal() {
        if (busy) return
        localChoices.removeAllViews()
        execute("Lesbare Downloads und USB-Speicher werden gesucht …", isTest = false) {
            val files = DirectLabFiles.find(this)
            main.post {
                if (!isFinishing && !isDestroyed) {
                    if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
                        choice("Dateizugriff erlauben (optional)") { requestStorageAccess() }
                    }
                    files.forEach { file -> choice("${file.name} · ${file.length() / DirectLabPolicy.MIB} MiB\n${file.parent}") { importFile(file) } }
                    choice("← Speicherorte") { browseRoots() }
                }
            }
            if (files.isEmpty()) "Keine lesbare ZIP gefunden. ${storageHint()}\nFalls der Browser privat gespeichert hat: Modell vom Handy empfangen."
            else "${files.size} ZIP-Kandidaten gefunden. Modell mit OK auswählen. Inhalt wird vor Installation geprüft."
        }
    }

    private fun importFile(file: File) = execute("Modell wird geprüft und importiert …", isTest = false) {
        installModel(file.inputStream())
        "Modell verifiziert. Test kann gestartet werden."
    }

    @Suppress("DEPRECATION")
    private fun lanAddress(): InetAddress? {
        val manager = getSystemService(ConnectivityManager::class.java) ?: return null
        return manager.allNetworks.asSequence().filter { network ->
            val caps = manager.getNetworkCapabilities(network)
            caps != null && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }.flatMap { network ->
            manager.getLinkProperties(network)?.linkAddresses.orEmpty().asSequence().map { it.address }
        }.firstOrNull(DirectLabTransfer::privateIpv4)
    }

    private fun receiveModel() = execute("Lokaler Empfang wird vorbereitet …", isTest = false,
        timeoutMs = DirectLabTransfer.WINDOW_MS + 30_000L) {
        val address = checkNotNull(lanAddress()) { "TV mit einem privaten WLAN/LAN verbinden." }
        DirectLabTransfer.receive(address, ready = { url ->
            main.post {
                if (!isFinishing && !isDestroyed) showStatus(
                    "Am Handy im selben vertrauenswürdigen WLAN öffnen:\n\n$url\n\nZIP auswählen und senden. Empfang endet nach Import oder Abbruch. Nicht im Gastnetz verwenden."
                )
            }
        }, install = { body -> installModel(body, body::finish) })
        "Modell verifiziert. Test kann gestartet werden."
    }

    private fun installModel(input: InputStream, beforeCommit: () -> Unit = {}) {
        var lastUpdate = 0L
        DirectLabBundle.install(input, folder, progress = { bytes ->
            val now = SystemClock.elapsedRealtime()
            if (now - lastUpdate >= 500L) {
                lastUpdate = now
                val amount = bytes / DirectLabPolicy.MIB
                main.post { if (busy && !isFinishing && !isDestroyed) showStatus("Import: $amount MiB extrahiert …") }
            }
        }, beforeCommit = {
            main.post { if (busy && !isFinishing && !isDestroyed) showStatus("SHA-256 wird geprüft …") }
            beforeCommit()
        })
    }

    private fun pickModel(external: Boolean = false) {
        val intent = Intent(if (external) Intent.ACTION_GET_CONTENT else Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // Some TV browsers/providers label ZIPs with incorrect MIME types.
        // The pinned archive verifier, not the picker MIME, decides acceptance.
        val launch = if (external) Intent.createChooser(intent, "Datei-App auswählen") else intent
        try {
            showStatus(if (external) "Eine kompatible Datei-App und die Modell-ZIP auswählen." else "Modell-ZIP auswählen.")
            startActivityForResult(launch, PICK_MODEL)
        } catch (_: android.content.ActivityNotFoundException) {
            refresh("Keine kompatible Datei-App vorhanden. Bitte Handy-Empfang verwenden.")
        } catch (e: SecurityException) {
            refresh("Dateiauswahl nicht erlaubt. Bitte Handy-Empfang verwenden.")
        }
    }

    @Deprecated("Activity result is local to this isolated diagnostic screen")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (busy) return
        if (resultCode != RESULT_OK) {
            if (requestCode == PICK_MODEL) refresh("Dateiauswahl abgebrochen. Dateimanager oder Handy-Empfang verfügbar.")
            return
        }
        val uri = data?.data ?: data?.clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri
        if (uri == null) {
            if (requestCode == PICK_MODEL) refresh("Datei-App hat keine Datei zurückgegeben. Bitte eine andere Datei-App oder Handy-Empfang verwenden.")
            return
        }
        if (requestCode == SAVE_REPORT) {
            execute("Bericht wird gespeichert …", isTest = false) {
                val bytes = report.readFully()
                checkNotNull(contentResolver.openOutputStream(uri, "w")).use { it.write(bytes) }
                "Bericht gespeichert."
            }
            return
        }
        if (requestCode != PICK_MODEL) return
        if (uri.scheme != "content" && uri.scheme != "file") {
            refresh("Nicht unterstützter Dateilink. Bitte eine lokale ZIP auswählen.")
            return
        }
        execute("Modell wird geprüft und importiert …", isTest = false) {
            installModel(checkNotNull(contentResolver.openInputStream(uri)))
            "Modell verifiziert. Test kann gestartet werden."
        }
    }

    private fun execute(message: String, isTest: Boolean, timeoutMs: Long = DirectLabPolicy.TIMEOUT_MS, action: () -> String) {
        if (busy) return
        busy = true; testing = isTest; refresh(message)
        cancelButton.requestFocus()
        main.postDelayed(watchdog, timeoutMs)
        worker.execute {
            val result = try {
                check(modelLock.beginMaintenance()) { "Bitte laufende Untertitel beenden und erneut versuchen." }
                try { action() } finally { modelLock.endMaintenance() }
            } catch (e: Exception) { "Fehler: ${e.message ?: e.javaClass.simpleName}" }
            main.post {
                main.removeCallbacks(watchdog)
                busy = false; testing = false
                if (!isFinishing && !isDestroyed) {
                    refresh(result)
                    if (folder.exists()) testButton.requestFocus()
                    else if (localChoices.childCount > 0) localChoices.getChildAt(0).requestFocus()
                    else receiveButton.requestFocus()
                }
            }
        }
    }

    private fun startHybridTest() = execute(
        "Phase 12: RAM-geschützter Test mit synthetischer Sprache. Keine Wiedergabe starten …",
        isTest = true, timeoutMs = 180_000L
    ) {
        summarize(DirectHybridLab(this, folder, ::save).run())
    }

    private fun startTest() = execute("Test läuft. Bitte nicht zur Wiedergabe wechseln …", isTest = true) {
        val samples = JSONArray()
        val checkpoints = JSONArray()
        val groups = JSONArray()
        var differences = 0
        val data = JSONObject().put("schema", 1).put("status", "running")
            .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("abis", JSONArray(Build.SUPPORTED_ABIS.toList())).put("process_64_bit", Process.is64Bit())
            .put("sdk", Build.VERSION.SDK_INT).put("policy", "split-group3/no-opt/1-thread/no-prepack")
            .put("revision", DirectLabPolicy.REVISION).put("samples", samples).put("checkpoints", checkpoints)
            .put("groups", groups)
            .put("audio_tested", false).put("playback_tested", false)
        val manager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        var lastSample = Long.MIN_VALUE
        var peak = 0L
        var previousStage = ""
        val started = SystemClock.elapsedRealtime()
        fun checkpoint(stage: String, extraMiB: Long) {
            check(!Thread.currentThread().isInterrupted) { "Cancelled" }
            val now = SystemClock.elapsedRealtime()
            val changed = stage != previousStage
            if (!changed && lastSample != Long.MIN_VALUE && now - lastSample < 250L) return
            lastSample = now; previousStage = stage
            val memory = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
            val raw = File("/proc/self/status").readText()
            val rss = checkNotNull(DirectLabPolicy.memoryKb(raw, "VmRSS")) { "RSS unavailable" }
            val hwm = checkNotNull(DirectLabPolicy.memoryKb(raw, "VmHWM")) { "HWM unavailable" }
            peak = maxOf(peak, rss, hwm)
            data.put("stage", stage).put("peak_rss_kib", peak)
                .put("last_rss_kib", rss).put("last_hwm_kib", hwm)
                .put("available_bytes", memory.availMem).put("threshold_bytes", memory.threshold)
                .put("elapsed_ms", now - started)
            if (changed && checkpoints.length() < 300) {
                checkpoints.put(JSONObject().put("stage", stage).put("elapsed_ms", now-started)
                    .put("rss_kib", rss).put("hwm_kib", hwm).put("available_bytes", memory.availMem))
                save(data)
            }
            check(peak <= 384 * 1024L && DirectLabPolicy.admitted(memory.availMem, memory.threshold, memory.lowMemory, extraMiB)) {
                "Sicherheitsstopp: RAM-Limit / Speicherdruck ($stage)"
            }
            if (changed && stage.startsWith("load:")) {
                val progress = "$stage · ${peak / 1024} MiB · ${samples.length()}/24"
                main.post { if (testing && !isFinishing) showStatus(progress) }
            }
        }
        try {
            save(data)
            checkpoint("admission", 256)
            DirectLabBundle.verify(folder)
            checkpoint("tokenizer", 64)
            val outputs = HashMap<String, String>()
            DirectLabEngine(folder, ::checkpoint).use { engine ->
                for (group in listOf(1, 3)) {
                    for (batch in SAMPLE_TEXTS.chunked(group)) {
                        val began = SystemClock.elapsedRealtime()
                        engine.translate(batch) { index, output, ready ->
                            val source = batch[index]
                            if (group == 1) outputs[source] = output
                            val same = outputs[source] == output
                            val host = HOST_OUTPUTS[SAMPLE_TEXTS.indexOf(source)] == output
                            if (!same || !host) differences++
                            samples.put(JSONObject().put("group", group).put("polish", source)
                                .put("arabic", output).put("ready_ms", ready)
                                .put("same_as_single", same).put("same_as_host", host))
                            save(data)
                        }
                        groups.put(JSONObject().put("size", batch.size)
                            .put("wall_ms_including_checkpoints", SystemClock.elapsedRealtime() - began))
                        save(data)
                    }
                }
            }
            checkpoint("finished", 0)
            data.put("status", if (differences == 0) "completed" else "completed-with-differences")
                .put("completed", samples.length()).put("differences", differences)
        } catch (e: Exception) {
            data.put("status", "stopped").put("completed", samples.length())
                .put("error", (e.message ?: e.javaClass.simpleName).take(1000))
        } finally { save(data) }
        summarize(data)
    }

    private fun save(data: JSONObject) {
        check(report.baseFile.parentFile?.let { it.isDirectory || it.mkdirs() } == true)
        val stream = report.startWrite()
        try { stream.write(data.toString(2).toByteArray(Charsets.UTF_8)); report.finishWrite(stream) }
        catch (e: Exception) { report.failWrite(stream); throw e }
    }

    private fun readReport(): JSONObject? = try { JSONObject(String(report.readFully(), Charsets.UTF_8)) }
        catch (_: Exception) { null }
    private fun summarize(data: JSONObject): String {
        if (data.optString("kind") == "hybrid-lab") {
            val rows = data.optJSONArray("modes") ?: JSONArray()
            return buildString {
                appendLine("Phase 12 · ${data.optString("status")}")
                appendLine("Nur Labortest. Live-Untertitel bleiben seriell.")
                appendLine("Peak RSS (Prozess): ${data.optLong("peak_rss_kib") / 1024} MiB")
                for (i in 0 until rows.length()) {
                    val row = rows.getJSONObject(i)
                    appendLine("${row.optString("mode")}: ${row.optString("status")} · ${row.optLong("wall_ms")} ms")
                    if (row.optString("status") != "completed") appendLine(row.optString("stop_reason", row.optString("error")))
                }
                appendLine("Letzter Schritt: ${data.optString("stage")}")
                appendLine("${data.optString("error")}")
                append("Bitte Bericht teilen.")
            }
        }
        return "Status: ${data.optString("status")}\n" +
        "Sätze: ${data.optJSONArray("samples")?.length() ?: 0}/24\n" +
        "Peak RSS: ${data.optLong("peak_rss_kib") / 1024} MiB\n" +
        "Letzter Schritt: ${data.optString("stage")}\n${data.optString("error")}\n" +
        "Abweichungen: ${data.optInt("differences")}\n" +
        (data.optJSONArray("samples")?.let { rows ->
            (0 until minOf(rows.length(), 12)).joinToString("\n") { i ->
                val row = rows.getJSONObject(i)
                "${row.optString("polish")} → ${row.optString("arabic")} (${row.optLong("ready_ms")} ms)"
            }
        } ?: "")
    }

    private fun exportReport() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/json").putExtra(Intent.EXTRA_TITLE, "MN-StreamX-Direct-Android-Report.json")
        try { startActivityForResult(intent, SAVE_REPORT) }
        catch (_: android.content.ActivityNotFoundException) { refresh("Kein Dateiauswahldienst vorhanden. Bitte Bericht teilen.") }
    }

    private fun shareReport() {
        try {
            val data = checkNotNull(readReport())
            val dir = File(cacheDir, "diagnostic-reports").apply { mkdirs() }
            val file = File(dir, "mnstreamx-diagnostics-direct-pl-ar.txt")
            file.writeText(data.toString(2))
            startActivity(DiagnosticSharing(this).intent(file, "Direktübersetzung – Bericht"))
        } catch (e: Exception) { refresh("Bericht kann nicht geteilt werden: ${e.message}") }
    }

    private fun terminateWorker() {
        // Only this non-exported diagnostic process may be terminated. Never kill the main app.
        if (android.app.Application.getProcessName() != "$packageName:direct_lab") return
        finish()
        Process.killProcess(Process.myPid())
    }

    override fun onStop() {
        super.onStop()
        if (busy) terminateWorker()
    }
    override fun onDestroy() {
        main.removeCallbacks(watchdog)
        worker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_GITHUB_FILES = "direct_lab_github_files"
        private const val PICK_MODEL = 501
        private const val SAVE_REPORT = 502
        private val HOST_OUTPUTS = listOf(
            "صباح الخير، كيف حالك؟", "ستمطر الليلة", "لا أعرف ما حدث", "القطار سيغادر خلال 5 دقائق",
            "انتظر، سأعود حالاً", "لقد تحدثنا عن هذه المشكلة بالأمس لكننا لم نجد حلاً بعد",
            "لا تفتحي الباب حتى أعود", "هل يمكنك أن تعيد الجملة الأخيرة؟", "سوف نلتقي غداً في الثامنة",
            "لم أشتري تذكرة لأن القطار كان متأخراً", "هذا ليس صحيحاً، علينا التحقق من المعلومات",
            "إذا كان لديك وقت لنتحدث عن هذا بعد العمل"
        )
        private val SAMPLE_TEXTS = listOf(
            "Dzień dobry, jak się masz?", "Dzisiaj będzie padał deszcz.", "Nie wiem, co się stało.",
            "Pociąg odjeżdża za pięć minut.", "Proszę poczekać, zaraz wrócę.",
            "Wczoraj rozmawialiśmy o tym problemie, ale nadal nie znaleźliśmy rozwiązania.",
            "Nie otwieraj drzwi, dopóki nie wrócę.", "Czy możesz powtórzyć ostatnie zdanie?",
            "Spotkamy się jutro o godzinie ósmej.", "Nie kupiłem biletu, ponieważ pociąg był opóźniony.",
            "To nie jest prawda. Musimy sprawdzić informacje.", "Jeśli masz czas, porozmawiajmy o tym po pracy."
        )
    }
}