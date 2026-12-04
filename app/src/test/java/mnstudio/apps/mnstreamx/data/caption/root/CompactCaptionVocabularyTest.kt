package mnstudio.apps.mnstreamx.data.caption.root

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile

class CompactCaptionVocabularyTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun source(text: String) = temporary.newFile().apply { writeText(text, Charsets.UTF_8) }
    private fun target() = temporary.root.resolve("index.bin")
    @Test fun preservesGlobalIdsAndUnicodeThroughHashCollisions() {
        val vocabulary = linkedMapOf("<unk>" to 0, "</s>" to 1, "▁مرحبا" to 2, "▁zażółć" to 3,
            ">>ara<<" to 4, "▁भारत" to 5, "x" to 6, "▁😀" to 7)
        val json = com.google.gson.Gson().toJson(vocabulary)
        CompactCaptionVocabulary.build(source(json), target(), vocabulary.size)
        CompactCaptionVocabulary(target(), vocabulary.size).use { index ->
            for ((piece, id) in vocabulary) { assertEquals(id, index.id(piece)); assertEquals(piece, index.piece(id)) }
            assertNull(index.id("missing"))
        }
    }
    @Test fun duplicateIdsDoNotPublishPartialIndex() {
        assertThrows(IllegalArgumentException::class.java) {
            CompactCaptionVocabulary.build(source("{\"<unk>\":0,\"</s>\":0}"), target(), 2)
        }
        assertFalse(target().exists())
    }
    @Test fun duplicatePiecesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            CompactCaptionVocabulary.build(source("{\"<unk>\":0,\"</s>\":1,\"<unk>\":2}"), target(), 3)
        }
    }
    @Test fun corruptedPayloadRangeIsRejectedBeforeLookup() {
        CompactCaptionVocabulary.build(source("{\"<unk>\":0,\"</s>\":1}"), target(), 2)
        RandomAccessFile(target(), "rw").use { it.seek(32); it.writeInt(-1) }
        assertThrows(IllegalArgumentException::class.java) { CompactCaptionVocabulary(target(), 2) }
    }
    @Test fun closedVocabularyCannotBeRead() {
        CompactCaptionVocabulary.build(source("{\"<unk>\":0,\"</s>\":1}"), target(), 2)
        val index = CompactCaptionVocabulary(target(), 2); index.close(); index.close()
        assertThrows(IllegalStateException::class.java) { index.id("<unk>") }
    }
    @Test fun mismatchedVocabularySizeIsRejected() {
        CompactCaptionVocabulary.build(source("{\"<unk>\":0,\"</s>\":1}"), target(), 2)
        assertThrows(IllegalArgumentException::class.java) { CompactCaptionVocabulary(target(), 3) }
    }
}