package mnstudio.apps.mnstreamx.data.datastore

import android.content.Context
import mnstudio.apps.mnstreamx.domain.performance.LiveStabilityPreferences
import mnstudio.apps.mnstreamx.domain.performance.LiveStabilityPreferencesCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Four device-local, non-secret values. SharedPreferences loads its tiny file once;
 * the application warms it before the first live selection. No disk writes on the player thread.
 * Readers see the last committed settings even while a write is in flight or fails. */
internal class DeviceLiveStabilitySettings private constructor(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)
    @Volatile private var committed: LiveStabilityPreferences? = null
    private val initialLock = Any()
    private val writer = Mutex()
    fun read(): LiveStabilityPreferences = committed ?: synchronized(initialLock) {
        committed ?: LiveStabilityPreferencesCodec.decode(preferences.all).also { committed = it }
    }
    suspend fun load(): LiveStabilityPreferences = withContext(Dispatchers.IO) { read() }
    suspend fun save(value: LiveStabilityPreferences): Boolean = withContext(Dispatchers.IO) {
        writer.withLock {
            read()
            val editor = preferences.edit()
            for ((key, field) in LiveStabilityPreferencesCodec.encode(value)) when (field) {
                is String -> editor.putString(key, field)
                is Boolean -> editor.putBoolean(key, field)
                else -> error("Unsupported stability setting")
            }
            // commit() can mutate SharedPreferences' in-memory map before a disk failure.
            // Publish only acknowledged writes to our own application snapshot.
            val saved = editor.commit()
            if (saved) committed = value
            saved
        }
    }
    companion object {
        internal const val NAME = "live_stability_settings_s6"
        @Volatile private var instance: DeviceLiveStabilitySettings? = null
        fun forApp(context: Context): DeviceLiveStabilitySettings = instance ?: synchronized(this) {
            instance ?: DeviceLiveStabilitySettings(context.applicationContext).also { instance = it }
        }
        fun warm(context: Context) { forApp(context) }
    }
}