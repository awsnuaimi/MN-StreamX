package mnstudio.apps.mnstreamx.data.caption.direct

/** Keep the tested decoder's 48-token ceiling; split recognized speech without dropping words. */
internal object DirectLivePolicy {
    const val DEADLINE_MS = 12_000L
    const val RSS_LIMIT_KIB = 384 * 1024L
    private const val MAX_WORDS = 12
    private const val MAX_CHARS = 100

    fun chunks(text: String): List<String> {
        require(text.length <= 2000) { "Caption exceeds input limit" }
        val parts = mutableListOf<String>()
        val words = mutableListOf<String>()
        var chars = 0
        fun flush() {
            if (words.isNotEmpty()) parts.add(words.joinToString(" "))
            words.clear(); chars = 0
        }
        // Vosk endpoint boundaries must survive grouping. Translating two
        // independent utterances as one can change speaker, negation or subject.
        val tokens = Regex("\\S+")
        for (utterance in text.lineSequence()) {
            for (match in tokens.findAll(utterance)) {
                val word = match.value
                require(word.length <= MAX_CHARS) { "Caption word exceeds input limit" }
                if (words.size >= MAX_WORDS || chars + 1 + word.length > MAX_CHARS) flush()
                chars += word.length + if (words.isEmpty()) 0 else 1
                words.add(word)
                if (word.last() in ".?!;…") flush()
            }
            flush()
        }
        return parts
    }

    /** No waiting for future speech. These thresholds are conservative trial settings. */
    fun groupSize(remaining: Int, availableBytes: Long, rssKiB: Long): Int {
        require(remaining > 0)
        val limit = when {
            rssKiB <= 256 * 1024L && availableBytes >= 512 * DirectLabPolicy.MIB -> 3
            rssKiB <= 300 * 1024L && availableBytes >= 416 * DirectLabPolicy.MIB -> 2
            else -> 1
        }
        return minOf(remaining, limit, DirectLabPolicy.MAX_GROUP)
    }

    fun select(source: String, target: String, installed: Boolean): Boolean =
        source == "pl" && target == "ar" && installed
}