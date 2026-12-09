package mnstudio.apps.mnstreamx

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import mnstudio.apps.mnstreamx.data.diagnostics.DeviceLivePlaybackHistory
import mnstudio.apps.mnstreamx.data.image.AppImageLoader
import mnstudio.apps.mnstreamx.domain.performance.LivePlaybackHealthJournal
import dagger.hilt.android.HiltAndroidApp

@HiltAndroidApp
class IptvApplication : Application(), ImageLoaderFactory {
    override fun onCreate() {
        super.onCreate()
        if (Application.getProcessName() in setOf("$packageName:direct_lab", "$packageName:caption_root_lab")) return
        mnstudio.apps.mnstreamx.data.datastore.DeviceLiveStabilitySettings.warm(this)
        LivePlaybackHealthJournal.attachHistory(DeviceLivePlaybackHistory.forApp(this))
        // A newly installed app has a fresh process. Never remove an APK for a newer version.
        if (Application.getProcessName() == packageName) Thread({
            try {
                val installed = packageManager.getPackageInfo(packageName, 0).longVersionCode
                mnstudio.apps.mnstreamx.data.update.InstalledUpdateCleanup.clean(
                    java.io.File(cacheDir, "app-updates"), installed)
            } catch (_: Exception) {
                // Best-effort cache maintenance must not interfere with playback or startup.
            }
        }, "installed-update-cleanup").start()
    }

    override fun newImageLoader(): ImageLoader = AppImageLoader.create(this)
}
