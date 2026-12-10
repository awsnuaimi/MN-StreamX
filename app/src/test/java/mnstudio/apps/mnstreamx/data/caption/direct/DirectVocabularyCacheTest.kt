package mnstudio.apps.mnstreamx.data.caption.direct

import mnstudio.apps.mnstreamx.data.caption.PackedMarianVocabulary
import org.junit.Test

class DirectVocabularyCacheTest {
    private val entries = listOf("<unk>", "</s>", ">>ara<<", "▁Nie", "wiem", "العربية", "żółć", "𐐷", "Aa", "BB", "?")
    private fun table() = PackedMarianVocabulary.build(entries.size, 256) { accept ->
        entries.indices.reversed().forEach { accept(entries[it], it) }
    }
    @Test fun exactIdsAndPiecesIncludingUnicodeAndUnknown() {
        val vocabulary = table()
        entries.forEachIndexed { id, piece ->
            check(vocabulary.id(piece) == id); check(vocabulary.piece(id) == piece)
        }
        check(vocabulary.id("unknown") == null && vocabulary.id("▁nie") == null)
        check(vocabulary.id("\uD800") == null)
        check(runCatching { vocabulary.piece(-1) }.isFailure)
        check(runCatching { vocabulary.piece(entries.size) }.isFailure)
    }
    @Test fun duplicatesAndIncompleteTablesAreRejected() {
        check(runCatching { PackedMarianVocabulary.build(2, 20) { it("a", 0); it("a", 1) } }.isFailure)
        check(runCatching { PackedMarianVocabulary.build(2, 20) { it("a", 0); it("b", 0) } }.isFailure)
        check(runCatching { PackedMarianVocabulary.build(2, 20) { it("a", 0) } }.isFailure)
        check(runCatching { PackedMarianVocabulary.build(1, 20) { it("a", 2) } }.isFailure)
        check(runCatching { PackedMarianVocabulary.build(1, 1) { it("ab", 0) } }.isFailure)
    }
    @Test fun cacheReusesAndRebuildsAfterClear() {
        val cache = DirectVocabularyCache(); var builds = 0; var hits = 0
        fun acquire() = cache.acquire({ builds++; table() }, { hits++ })
        val first = acquire(); check(acquire() === first)
        check(builds == 1 && hits == 1 && cache.hasValue())
        cache.clear(); check(!cache.hasValue()); check(acquire() !== first)
        check(builds == 2 && hits == 1)
    }
    @Test fun cancelledBuildDoesNotPublishPartialTable() {
        val cache = DirectVocabularyCache()
        check(runCatching { cache.acquire({ throw java.util.concurrent.CancellationException() }) }.isFailure)
        check(!cache.hasValue()); check(cache.acquire(::table).id("العربية") == 5)
    }
    @Test fun conservativeRetentionRespectsAndroidThresholdAndLowMemory() {
        val m = DirectLabPolicy.MIB
        check(DirectVocabularyCache.retain(329*m, 64*m, false))
        check(!DirectVocabularyCache.retain(296*m, 64*m, false))
        check(!DirectVocabularyCache.retain(295*m, 64*m, false))
        check(!DirectVocabularyCache.retain(500*m, 64*m, true))
        check(!DirectVocabularyCache.retain(500*m, Long.MAX_VALUE, false))
        check(!DirectVocabularyCache.retain(340*m, 128*m, false))
    }
    @Test fun fullSizeTableKeepsExactIdsAndBoundedArrays() {
        val count = 65_001
        val vocabulary = PackedMarianVocabulary.build(count, 2_197_005) { accept ->
            repeat(count) { accept("piece-$it", it) }
        }
        repeat(count) { check(vocabulary.id("piece-$it") == it && vocabulary.piece(it) == "piece-$it") }
        check(vocabulary.arrayBytes < 4 * DirectLabPolicy.MIB)
    }
}
