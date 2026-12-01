package mnstudio.apps.mnstreamx.domain.caption

/** Session-local exact matches only. No disk storage and no reuse across language routes. */
internal class CaptionTranslationCache(private val capacity: Int = 16) {
    init { require(capacity in 1..16) }
    private val entries = LinkedHashMap<String, String>(capacity, 0.75f, true)

    operator fun get(source: String): String? = entries[source]

    fun remember(source: String, translated: String) {
        if (source.length !in 1..2000 || !CaptionTextQuality.usable(translated)) return
        entries[source] = translated
        if (entries.size > capacity) entries.remove(entries.keys.first())
    }
}