package mnstudio.apps.mnstreamx.data.caption.direct

import org.junit.Test

class DirectUtteranceDeliveryTest {
    @Test fun completedUtteranceSurvivesUnfinishedNeighbor() {
        val delivered = mutableListOf<Pair<Int, String>>()
        val result = DirectUtteranceDelivery(listOf(1, 2)) { index, value -> delivered.add(index to value) }
        result.accept(0, "الأولى")
        result.accept(1, "جزء")
        check(delivered == listOf(0 to "الأولى") && !result.complete)
        result.accept(2, "ثان")
        check(delivered == listOf(0 to "الأولى", 1 to "جزء ثان") && result.complete)
    }
    @Test fun outOfOrderPartsKeepTheirOriginalOrder() {
        val delivered = mutableListOf<Pair<Int, String>>()
        val result = DirectUtteranceDelivery(listOf(2, 1)) { index, value -> delivered.add(index to value) }
        result.accept(1, "ثان")
        result.accept(2, "مستقلة")
        check(delivered == listOf(1 to "مستقلة"))
        result.accept(0, "أول")
        check(delivered == listOf(1 to "مستقلة", 0 to "أول ثان") && result.complete)
    }
    @Test fun rejectedPartDoesNotBecomePartialTranslation() {
        val delivered = mutableListOf<Pair<Int, String>>()
        val result = DirectUtteranceDelivery(listOf(0, 2, 1)) { index, value -> delivered.add(index to value) }
        result.deliverEmptyInputs(); result.deliverEmptyInputs()
        result.accept(1, ""); result.accept(0, "جزء صالح"); result.accept(2, "أخرى")
        check(delivered == listOf(0 to "", 1 to "", 2 to "أخرى") && result.complete)
    }
    @Test fun duplicateNativeCallbackCannotPublishTwice() {
        val delivered = mutableListOf<Pair<Int, String>>()
        val result = DirectUtteranceDelivery(listOf(1)) { index, value -> delivered.add(index to value) }
        result.accept(0, "صحيح")
        check(runCatching { result.accept(0, "مكرر") }.exceptionOrNull() is IllegalStateException)
        check(delivered == listOf(0 to "صحيح"))
    }
}
