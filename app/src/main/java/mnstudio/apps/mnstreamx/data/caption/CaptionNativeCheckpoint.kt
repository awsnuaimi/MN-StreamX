package mnstudio.apps.mnstreamx.data.caption

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import androidx.annotation.Keep
import mnstudio.apps.mnstreamx.domain.caption.CaptionCrashRecord
import java.io.File

/** Android retains this small summary with the worker's exit record, including native crashes. */
internal object CaptionNativeCheckpoint {
    private const val PREFIX = "MNX1:"
    private val stages = setOf("VOSK_MODEL", "VOSK_RECOGNIZER", "VOSK_DECODE", "VOSK_RELEASE",
        "BERGAMOT_UNPACK", "BERGAMOT_MODEL", "BERGAMOT_TRANSLATE", "BERGAMOT_RELEASE", "SERVICE_READY")
    private var manager: ActivityManager? = null
    private var previous: String? = null
    private var crashFile: File? = null
    private var armedPath: String? = null
    private var capture: CaptionNativeCapture? = null
    private var unavailable = false

    @Synchronized fun configure(context: Context, token: String?) {
        crashFile = CaptionNativeCrashFiles.resolve(context, token)
    }

    private fun capture(stage: String) {
        val file = crashFile ?: return
        if (unavailable || (capture == null && !stage.startsWith("BERGAMOT_"))) return
        try {
            val native = capture ?: CaptionNativeCapture().also { capture = it }
            val index = CaptionCrashRecord.stages.indexOf(stage)
            if (armedPath != file.absolutePath) {
                if (native.arm(file.absolutePath, index)) armedPath = file.absolutePath
            } else native.mark(index)
        } catch (_: LinkageError) { unavailable = true }
        catch (_: RuntimeException) { /* Recording must not interrupt translation. */ }
    }

    @Synchronized fun attach(context: Context) {
        manager = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        previous = null
        crashFile = null
        mark("SERVICE_READY")
    }

    @Synchronized fun mark(stage: String) {
        if (stage !in stages) return
        capture(stage)
        if (Build.VERSION.SDK_INT < 30 || stage == previous) return
        val activity = manager ?: return
        try {
            activity.setProcessStateSummary((PREFIX + stage).toByteArray(Charsets.US_ASCII))
            previous = stage
        } catch (_: RuntimeException) { /* Exit summaries can be restricted by the device. */ }
    }

    fun read(summary: ByteArray?): String {
        if (summary == null || summary.size > 128) return "UNKNOWN"
        val encoded = summary.toString(Charsets.US_ASCII)
        if (!encoded.startsWith(PREFIX)) return "UNKNOWN"
        return encoded.removePrefix(PREFIX).takeIf { it in stages } ?: "UNKNOWN"
    }
}

/** Loaded only in the worker when it first enters a Bergamot operation. */
@Keep
internal class CaptionNativeCapture {
    external fun arm(path: String, stage: Int): Boolean
    external fun mark(stage: Int)
    companion object { init { System.loadLibrary("mnx-whisper") } }
}