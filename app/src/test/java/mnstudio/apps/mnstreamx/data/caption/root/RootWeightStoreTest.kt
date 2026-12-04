package mnstudio.apps.mnstreamx.data.caption.root

import org.junit.Assert.*
import org.junit.Test

class RootWeightStoreTest {
    @Test fun byteCountDistinguishesQuantizedAndFloatWeights() {
        assertEquals(33280512L, RootWeightStore.byteSize(2, listOf(65001, 512)))
        assertEquals(65536L, RootWeightStore.byteSize(1, listOf(128, 128)))
    }
    @Test fun refusesOverflowAndUnsupportedWeightTypes() {
        for (shape in listOf(emptyList(), listOf(0L), listOf(-1L), listOf(1000000L, 1000000L)))
            assertThrows(IllegalArgumentException::class.java) { RootWeightStore.byteSize(1, shape) }
        assertThrows(IllegalStateException::class.java) { RootWeightStore.byteSize(10, listOf(128)) }
    }
}