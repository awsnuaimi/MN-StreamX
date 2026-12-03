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
            destination[index] = if (!value.isFinite()) 0 else (value.coerceIn(-1f, 1f) * 32768f)
                .toInt().coerceIn(-32768, 32767).toShort()
        }
    }
}