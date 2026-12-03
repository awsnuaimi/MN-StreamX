package mnstudio.apps.mnstreamx.domain.caption

/** Only completed, full-sized groups. Rates are weighted by actual audio duration. */
internal class DirectGroupMeasurements {
    data class Measurement(val count: Long = 0, val audioMs: Long = 0,
        val wallMs: Long = 0, val ready: Long = 0)
    private val values = mutableMapOf(3 to Measurement(), 4 to Measurement(), 6 to Measurement())
    fun observe(windows: Int, audioMs: Long, wallMs: Long, ready: Int) {
        val previous = values[windows] ?: return
        if (audioMs !in windows * 1_800L..windows * 2_000L || wallMs <= 0 || ready < 0) return
        values[windows] = Measurement(previous.count + 1, previous.audioMs + audioMs,
            previous.wallMs + wallMs, previous.ready + ready)
    }
    fun snapshot(windows: Int): Measurement = values.getValue(windows)
    fun record() {
        for ((size, name) in listOf(3 to "THREE", 4 to "FOUR", 6 to "SIX")) {
            val row = snapshot(size)
            CaptionDiagnosticJournal.record("DIRECT_${name}_TOTAL", 0,
                "n=${row.count},audio_ms=${row.audioMs},wall_ms=${row.wallMs},ready=${row.ready}")
        }
    }
}