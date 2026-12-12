package mnstudio.apps.mnstreamx.data.caption.direct

/** Experiment only. These are conservative admission estimates, not device measurements. */
internal object DirectLabPolicy {
    const val MIB = 1048576L
    const val MAX_GROUP = 3
    const val MAX_ARCHIVE_BYTES = 260 * MIB
    const val TIMEOUT_MS = 300_000L
    const val PREFIX = ">>ara<<"
    const val REVISION = "0284a0a28fef5f4a87984e1887a6fd64cdb58604"
    data class Graph(val bytes: Long, val sha256: String)
    // Phase 5 audit, exact tested artifact; do not silently accept different executable graphs.
    val graphs = linkedMapOf(
        "encoder_model.onnx" to Graph(52761711L, "b9c874f183529bc53b5a3e7839b425b353a05d0e46a7acff3bb824ab2a54d29f"),
        "decoder_model.onnx" to Graph(92922265L, "faf3ef80b5581d0eed1f14b9786834bb149650c4631642451a9d0bc5d4ea3a4d"),
        "decoder_with_past_model.onnx" to Graph(89672140L, "2f8f590f4f10c8fe1039d9ed5db834e0e60e8e2a437cceb99aa711c72f433ab4")
    )
    val metadata = setOf("config.json", "vocab.json", "source.spm", "target.spm", "tokenizer_config.json",
        "UPSTREAM-README.md", "LICENSE", "NOTICE")
    val names = graphs.keys + metadata + "manifest.json"
    fun limit(name: String): Long = graphs[name]?.bytes ?: when (name) {
        "manifest.json", "config.json", "tokenizer_config.json" -> 65536L
        "vocab.json", "source.spm", "target.spm" -> 8 * MIB
        "UPSTREAM-README.md", "LICENSE", "NOTICE" -> MIB
        else -> throw IllegalArgumentException("Unknown package entry")
    }
    fun admitted(available: Long, threshold: Long, low: Boolean, extraMiB: Long): Boolean =
        !low && available > maxOf(96 * MIB, threshold.coerceAtLeast(0)) + extraMiB * MIB
    fun tokenLimit(input: Int): Int { require(input in 1..192); return (input * 2 + 12).coerceIn(16, 48) }
    /** /proc/self/status is read on both the live and lab paths. Scan only the matching line.
     * Do not allocate every preceding line or compile a regex for each memory counter. */
    fun memoryKb(status: String, key: String): Long? {
        val prefix = "$key:"
        var index = status.indexOf(prefix)
        while (index >= 0 && index != 0 && status[index - 1] != '\n' && status[index - 1] != '\r') {
            index = status.indexOf(prefix, index + 1)
        }
        if (index < 0) return null
        index += prefix.length
        fun spaces() {
            while (index < status.length && (status[index] == ' ' || status[index] == '\t')) index++
        }
        spaces()
        val start = index
        while (index < status.length && status[index] in '0'..'9') index++
        val amount = status.substring(start, index).toLongOrNull() ?: return null
        val afterNumber = index
        spaces()
        if (amount <= 0L || index == afterNumber || !status.startsWith("kB", index)) return null
        index += 2
        spaces()
        return if (index == status.length || status[index] == '\n' || status[index] == '\r') amount else null
    }
}
