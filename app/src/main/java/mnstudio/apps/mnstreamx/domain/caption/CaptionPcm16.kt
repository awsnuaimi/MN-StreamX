package mnstudio.apps.mnstreamx.domain.caption

/** Our player uses normalized floats; Vosk's short API requires signed PCM16. */
object CaptionPcm16 {
    fun shorts(audio: FloatArray, offset: Int, count: Int): ShortArray {
        require(offset >= 0 && count >= 0 && offset <= audio.size - count)
        return ShortArray(count).also { fill(audio, offset, it) }
    }

    /** Reuse a synchronous native input buffer without changing PCM conversion. */
    fun fill(audio: FloatArray, offset: Int, destination: ShortArray) {
        require(offset >= 0 && offset <= audio.size - destination.size)
        for (index in destination.indices) {
            val value = audio[offset + index]
            // The common normalized PCM path needs neither of the old clamps.
            // Values strictly inside (-1, 1) cannot overflow signed PCM16.
            destination[index] = when {
                !value.isFinite() -> 0
                value >= 1f -> Short.MAX_VALUE
                value <= -1f -> Short.MIN_VALUE
                else -> (value * 32768f).toInt().toShort()
            }
        }
    }
}
