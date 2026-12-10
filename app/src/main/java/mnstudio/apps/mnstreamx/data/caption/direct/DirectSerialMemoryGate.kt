package mnstudio.apps.mnstreamx.data.caption.direct

/** Serial MT only. Reclaim once at a safe graph boundary, then re-read the same
 * admission limits. The callback never closes active tensors or changes a budget. */
internal class DirectSerialMemoryGate(private val read: () -> Sample,
    private val reclaim: () -> Boolean, private val active: () -> Unit) {
    data class Sample(val rssKiB: Long, val availableBytes: Long, val thresholdBytes: Long, val low: Boolean)
    enum class Reason { INVALID, RSS, SYSTEM, FREE }
    enum class Stage(val boundary: Boolean) {
        ADMISSION(true), TOKENIZER(true), ENCODER(true), FIRST_DECODER(true), CACHED_DECODER(true), OTHER(false);
        companion object {
            fun of(stage: String): Stage = when (stage) {
                "admission" -> ADMISSION
                "tokenizer" -> TOKENIZER
                "load:encoder_model.onnx" -> ENCODER
                "load:decoder_model.onnx" -> FIRST_DECODER
                "load:decoder_with_past_model.onnx" -> CACHED_DECODER
                else -> OTHER
            }
        }
    }
    data class Probe(val stage: Stage, val before: Sample, val after: Sample,
        val extraMiB: Long, val trimAttempted: Boolean, val trimCompleted: Boolean) {
        val requiredBytes: Long get() {
            val reserve = maxOf(96 * DirectLabPolicy.MIB, after.thresholdBytes.coerceAtLeast(0))
            val extra = extraMiB * DirectLabPolicy.MIB
            return reserve.coerceAtMost(Long.MAX_VALUE - extra) + extra
        }
        val reason: Reason? get() = when {
            after.rssKiB <= 0 -> Reason.INVALID
            after.rssKiB > DirectLivePolicy.RSS_LIMIT_KIB -> Reason.RSS
            after.low -> Reason.SYSTEM
            after.availableBytes <= requiredBytes -> Reason.FREE
            else -> null
        }
        // A free-RAM-only restart cannot establish recovery from an RSS refusal.
        val hasFreeRamBudget get() = reason != Reason.RSS && reason != Reason.INVALID
    }

    fun check(stageName: String, extraMiB: Long): Probe {
        require(extraMiB in 0..256)
        active()
        val stage = Stage.of(stageName)
        val before = read()
        active()
        val first = Probe(stage, before, before, extraMiB, false, false)
        if (first.reason == null || !stage.boundary || extraMiB == 0L || before.low ||
            first.reason == Reason.INVALID) return first
        // The serial engine invokes load checkpoints after closing the previous
        // session and before opening the next one. Its live result tensors remain owned.
        val completed = reclaim()
        active()
        val after = read()
        active()
        return Probe(stage, before, after, extraMiB, true, completed)
    }
}
