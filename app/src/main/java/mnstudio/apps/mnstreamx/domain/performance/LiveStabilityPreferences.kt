package mnstudio.apps.mnstreamx.domain.performance

enum class LiveFormatPreferenceMode { AUTO, PREFER_TS, PREFER_HLS;
    fun preferredFormat(): LiveStreamFormatHint? = when (this) {
        AUTO -> null
        PREFER_TS -> LiveStreamFormatHint.TS
        PREFER_HLS -> LiveStreamFormatHint.HLS
    }
}
enum class LiveBufferPreferenceMode { ADAPTIVE, NORMAL, HIGH, MAXIMUM;
    fun manualProfile(): LiveBufferProfile? = when (this) {
        ADAPTIVE -> null
        NORMAL -> LiveBufferProfile.NORMAL
        HIGH -> LiveBufferProfile.HIGH
        MAXIMUM -> LiveBufferProfile.MAXIMUM
    }
}

/** Device-wide preferences, captured once per live selection. Not subscription credentials. */
data class LiveStabilityPreferences(
    val format: LiveFormatPreferenceMode = LiveFormatPreferenceMode.AUTO,
    val buffer: LiveBufferPreferenceMode = LiveBufferPreferenceMode.ADAPTIVE,
    val fallback: Boolean = true,
    val reconnect: Boolean = true
) {
    val canFallback: Boolean get() = fallback && reconnect
}

internal object LiveStabilityPreferencesCodec {
    fun decode(values: Map<String, *>): LiveStabilityPreferences = LiveStabilityPreferences(
        enumValues<LiveFormatPreferenceMode>().firstOrNull { it.name == values["format"] } ?: LiveFormatPreferenceMode.AUTO,
        enumValues<LiveBufferPreferenceMode>().firstOrNull { it.name == values["buffer"] } ?: LiveBufferPreferenceMode.ADAPTIVE,
        values["fallback"] as? Boolean ?: true,
        values["reconnect"] as? Boolean ?: true
    )
    fun encode(value: LiveStabilityPreferences): Map<String, Any> = mapOf(
        "format" to value.format.name, "buffer" to value.buffer.name,
        "fallback" to value.fallback, "reconnect" to value.reconnect
    )
}