package mnstudio.apps.mnstreamx.data.caption

import android.app.ActivityManager
import android.content.Context
import android.os.Build

/** Android retains this small summary with the worker's exit record, including native crashes. */
internal object CaptionNativeCheckpoint {
    private const val PREFIX = "MNX1:"
    private val stages = setOf("VOSK_MODEL", "VOSK_RECOGNIZER", "VOSK_DECODE", "VOSK_RELEASE",
        "BERGAMOT_UNPACK", "BERGAMOT_MODEL", "BERGAMOT_TRANSLATE", "BERGAMOT_RELEASE", "SERVICE_READY")
    private var manager: ActivityManager? = null
    private var previous: String? = null

    @Synchronized fun attach(context: Context) {
        manager = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        previous = null
        mark("SERVICE_READY")
    }

    @Synchronized fun mark(stage: String) {
        if (Build.VERSION.SDK_INT < 30 || stage !in stages || stage == previous) return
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