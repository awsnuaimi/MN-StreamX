package mnstudio.apps.mnstreamx.data.caption

/** Cheap PCM16-domain gate for digitally flat audio only. Music and noise can
 * pass; this is deliberately not a voice detector or a confidence score. */
internal object VoskPcmSignal {
    fun present(samples: FloatArray): Boolean {
        var lowest = 32767
        var highest = -32768
        for (sample in samples) {
            val pcm = if (!sample.isFinite()) 0 else (sample.coerceIn(-1f, 1f) * 32768f)
                .toInt().coerceIn(-32768, 32767)
            lowest = minOf(lowest, pcm)
            highest = maxOf(highest, pcm)
            // Preserve even very quiet variations; skip only a <=1-LSB range.
            if (highest - lowest >= 2) return true
        }
        return false
    }
}