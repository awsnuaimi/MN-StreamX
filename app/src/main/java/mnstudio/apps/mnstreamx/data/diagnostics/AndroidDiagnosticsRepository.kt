package mnstudio.apps.mnstreamx.data.diagnostics

import android.content.Context
import mnstudio.apps.mnstreamx.data.network.HttpClient
import mnstudio.apps.mnstreamx.data.datastore.DeviceLiveStabilitySettings
import mnstudio.apps.mnstreamx.domain.diagnostics.*
import mnstudio.apps.mnstreamx.domain.model.*
import mnstudio.apps.mnstreamx.domain.repository.DiagnosticsRepository
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mnstudio.apps.mnstreamx.domain.performance.PerformanceJournal
import mnstudio.apps.mnstreamx.domain.performance.LivePlaybackHealthJournal
import mnstudio.apps.mnstreamx.data.image.ImageDiagnostics
import mnstudio.apps.mnstreamx.data.caption.root.ResidentLiveAttempt
import mnstudio.apps.mnstreamx.data.caption.root.ResidentLiveGate
import mnstudio.apps.mnstreamx.data.caption.root.ResidentActivationRecord

internal class AndroidDiagnosticsRepository(context: Context) : DiagnosticsRepository {
    private val app = context.applicationContext
    private val environment = AndroidDiagnosticSnapshot(context.applicationContext)
    private val liveHistory = DeviceLivePlaybackHistory.forApp(app)
    private val probe = DiagnosticSourceProbe(DiagnosticTransport(HttpClient.create().newBuilder()
        .connectTimeout(6,TimeUnit.SECONDS).readTimeout(8,TimeUnit.SECONDS).callTimeout(10,TimeUnit.SECONDS).build()))
    private val reports = DiagnosticReports(File(context.applicationContext.cacheDir,"diagnostic-reports"))
    override suspend fun snapshot() = withContext(Dispatchers.IO) {
        withMeasurements(environment.read())
    }
    override fun sourceKind(source: AppSettings) = probe.kind(source)
    override suspend fun probe(source: AppSettings,onCheck: (DiagnosticCheck) -> Unit) = probe.run(source,onCheck)
    override suspend fun export(snapshot: DiagnosticSnapshot, source: DiagnosticSource, sourceKey: String?,
        checks: List<DiagnosticCheck>, events: List<DiagnosticEvent>, language: HomeLanguage) = withContext(Dispatchers.IO) {
        reports.write(ResidentTrialReport.build(withMeasurements(snapshot).copy(
            formatAudit = DeviceLiveFormatMemory.forApp(app).snapshot(),
            appStorage = AppStorageScanner.scan(app.applicationInfo.dataDir.let { File(it).toPath() })
        ), source,sourceKey,checks,events,language))
    }

    private suspend fun withMeasurements(snapshot: DiagnosticSnapshot) = snapshot.copy(
        performance = PerformanceJournal.snapshot(),
        images = ImageDiagnostics.read(app),
        liveHealth = LivePlaybackHealthJournal.snapshot(),
        longLiveSelections = LivePlaybackHealthJournal.longSnapshot(),
        savedLiveInterruptions = liveHistory.snapshot(),
        liveSettings = try { DeviceLiveStabilitySettings.forApp(app).read() } catch (_: RuntimeException) { null },
        runtimeFaults = LiveRuntimeFaults.snapshot(),
        residentCaption = ResidentLiveAttempt.read(app.noBackupFilesDir.resolve("root-caption-lab")
            .resolve(ResidentLiveAttempt.FILE_NAME)),
        residentTrialArmed = ResidentLiveGate(app.noBackupFilesDir.resolve("root-caption-lab"), mnstudio.apps.mnstreamx.BuildConfig.VERSION_CODE.toLong())
            .enabled(CaptionSettings(translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK)),
        residentActivation = ResidentActivationRecord.read(app.noBackupFilesDir.resolve("root-caption-lab"))
    )
}
