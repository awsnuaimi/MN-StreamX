package mnstudio.apps.mnstreamx.data.caption.root

import android.app.Application
import android.view.View
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], manifest = Config.NONE, application = Application::class)
class RootEnduranceReportTest {
    private fun report(total: Long, paced: Boolean = true): JSONObject {
        val metrics = RootEnduranceMetrics(paced)
        for (i in 0 until 50) {
            val end = 3510L + i * 6000L
            val ready = end + 800L
            metrics.offer(true, 1)
            metrics.begin(ready, ready + 1)
            metrics.chunk(ready, 0, (end + 790) * 1000)
            metrics.finish(ready, end + total, end * 1000, 0, true,
                RootEnduranceMetrics.Stages((end + 790) * 1000, ready + 1, ready + 100, 400))
        }
        val mode = if (paced) LiveAudioValidationPolicy.PACED else LiveAudioValidationPolicy.FAST
        return JSONObject().put("mode", mode).put("status", "completed")
            .put("endurance_metrics", metrics.snapshot().toReport())
    }

    @Test fun germanSummaryShowsTheMediaP95EvenWhenTheQueueIsFast() {
        val data = report(5758)
        val message = RootEnduranceScreen.summary(data)
        assertTrue(message.contains("5758 ms"))
        assertTrue(message.contains("4000 ms"))
        assertTrue(message.contains("überschritten"))
        assertTrue(RootEnduranceScreen.summary(report(4000)).contains("eingehalten"))
        assertEquals("", RootEnduranceScreen.summary(data.put("status", "stopped")))
        val empty = report(2940)
        empty.getJSONObject("endurance_metrics").getJSONObject("media_end_to_result").put("p95_ms", JSONObject.NULL)
        assertTrue(RootEnduranceScreen.summary(empty).contains("Keine gültige"))
    }

    @Test fun boundedBreakdownContainsOnlyNumbersAndKeepsExistingDistributions() {
        val metrics = report(5758).getJSONObject("endurance_metrics")
        assertEquals(50, metrics.getInt("completed"))
        assertEquals(1, metrics.getJSONObject("queue_age").getInt("max_ms"))
        assertEquals(5758, metrics.getJSONObject("media_end_to_result").getInt("p95_ms"))
        assertEquals(4958, metrics.getJSONObject("endpoint_to_result").getInt("p95_ms"))
        assertEquals(800, metrics.getJSONObject("media_end_to_endpoint").getInt("p95_ms"))
        val breakdown = metrics.getJSONObject("latency_breakdown")
        assertEquals(4000, breakdown.getInt("p95_limit_ms"))
        assertFalse(breakdown.getBoolean("p95_within_limit"))
        assertEquals(50, breakdown.getInt("over_limit"))
        assertEquals(0, breakdown.getInt("unmatched"))
        val rows = breakdown.getJSONArray("slowest")
        assertEquals(6, rows.length())
        val allowed = setOf("attempt", "media_end_ms", "audio_tail_ms", "input_lag_at_endpoint_ms",
            "queue_ms", "admission_ms", "translation_ms", "mt_checks_included_ms", "total_ms")
        repeat(rows.length()) { i ->
            val row = rows.getJSONObject(i)
            assertEquals(allowed, row.keys().asSequence().toSet())
            for (key in allowed) assertTrue(row.get(key) is Number)
            assertEquals(i + 1, row.getInt("attempt"))
            assertEquals(400, row.getInt("mt_checks_included_ms"))
            assertEquals(5758, row.getInt("total_ms"))
        }
        assertTrue(breakdown.toString(2).toByteArray().size < 4096)
    }

    @Test fun fastOrUnfinishedInputDoesNotInventDisplayTiming() {
        val fast = report(5758, false)
        val metrics = fast.getJSONObject("endurance_metrics")
        assertTrue(metrics.getJSONObject("media_end_to_result").isNull("p95_ms"))
        assertFalse(metrics.has("latency_breakdown"))
        assertEquals("", RootEnduranceScreen.summary(fast))
        assertFalse(RootEnduranceMetrics(true).snapshot().toReport().has("latency_breakdown"))
    }

    @Test fun viewRequestIsScopedAndReportsFocusEventsWithoutAnAbsoluteTimestamp() {
        var clock = 19421L
        val view = View(RuntimeEnvironment.getApplication())
        for (previous in listOf(false, true)) {
            view.keepScreenOn = previous
            val screen = RootEnduranceScreen(view) { clock }
            assertTrue(view.keepScreenOn)
            assertTrue(screen.report().isNull("first_focus_loss_ms"))
            clock += 300000
            screen.focusLost()
            clock += 5000
            screen.focusLost()
            val receipt = screen.report()
            assertTrue(receipt.getBoolean("keep_screen_on_requested"))
            assertEquals(2, receipt.getInt("focus_losses"))
            assertEquals(300000L, receipt.getLong("first_focus_loss_ms"))
            screen.close()
            assertEquals(previous, view.keepScreenOn)
        }
    }
}
