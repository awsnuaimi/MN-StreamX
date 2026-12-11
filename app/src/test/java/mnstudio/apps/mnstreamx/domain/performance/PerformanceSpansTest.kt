package mnstudio.apps.mnstreamx.domain.performance

import org.junit.Assert.*
import org.junit.Test

class PerformanceSpansTest {
    @Test fun startupMilestonesUseSameClockAndRejectOldTickets() {
        var now = 0L; val recorder = PerformanceRecorder { now }; val spans = PerformanceSpans(recorder)
        val old = spans.start(PerformanceStage.ACTIVITY_HOME)
        now = 1_000_000L
        val current = spans.start(PerformanceStage.ACTIVITY_HOME)
        now = 3_000_000L
        assertFalse(spans.activityGate(old, PerformanceStage.ACTIVITY_RESET_GATE_READY))
        assertTrue(spans.activityGate(current, PerformanceStage.ACTIVITY_RESET_GATE_READY))
        assertFalse(spans.activityGate(current, PerformanceStage.ACTIVITY_RESET_GATE_READY))
        now = 8_000_000L
        assertTrue(spans.activityGate(current, PerformanceStage.ACTIVITY_NAV_HOST_READY))
        now = 10_000_000L
        assertTrue(spans.finish(current))
        assertFalse(spans.activityGate(current, PerformanceStage.ACTIVITY_NAV_HOST_READY))
        val rows = recorder.snapshot().associateBy { it.stage }
        assertEquals(2L, rows.getValue(PerformanceStage.ACTIVITY_RESET_GATE_READY).lastMs)
        assertEquals(7L, rows.getValue(PerformanceStage.ACTIVITY_NAV_HOST_READY).lastMs)
        assertEquals(9L, rows.getValue(PerformanceStage.ACTIVITY_HOME).lastMs)
    }

    @Test fun oldDrawAndDisposalCallbacksCannotFinishANewerActivitySpan() {
        var now = 0L;val recorder = PerformanceRecorder { now };val spans = PerformanceSpans(recorder)
        val old = spans.start(PerformanceStage.ACTIVITY_HOME);now = 2_000_000
        val current = spans.start(PerformanceStage.ACTIVITY_HOME)
        assertFalse(spans.finish(old));assertEquals(current,spans.currentTicket())
        now = 7_000_000;assertTrue(spans.finish(current));assertFalse(spans.finish(current))
        val row = recorder.snapshot().single();assertEquals(1,row.cancelled);assertEquals(1,row.complete);assertEquals(5L,row.p50Ms)
    }
    @Test fun leavingANavigationBeforeFramesRecordsCancellationForItsOwnScreen() {
        var now = 0L;val recorder = PerformanceRecorder { now };val spans = PerformanceSpans(recorder)
        val first = spans.start(PerformanceStage.NAV_COMPOSE,PerformanceScreen.HOME);now = 10_000_000
        val second = spans.start(PerformanceStage.NAV_COMPOSE,PerformanceScreen.SETTINGS)
        assertFalse(spans.finish(first));now = 13_000_000;spans.finish(second)
        val rows = recorder.snapshot().associateBy { it.screen }
        assertEquals(1,rows.getValue(PerformanceScreen.HOME).cancelled)
        assertEquals(3L,rows.getValue(PerformanceScreen.SETTINGS).p50Ms)
    }
    @Test fun unavailableTicketsDoNotCreateSyntheticMeasurements() {
        val recorder = PerformanceRecorder();val spans = PerformanceSpans(recorder)
        assertNull(spans.currentTicket());assertFalse(spans.finish(null));assertFalse(spans.finish(12));assertTrue(recorder.snapshot().isEmpty())
    }
    @Test fun userWaitIsNotPartOfHomeEntryMeasurement() {
        var now = 0L; val recorder = PerformanceRecorder { now }
        val activity = PerformanceSpans(recorder); val home = PerformanceSpans(recorder)
        val a = activity.start(PerformanceStage.ACTIVITY_TO_HOME_WALL)
        now = 545_000_000L
        assertTrue(activity.activityGate(a, PerformanceStage.ACTIVITY_NAV_HOST_READY))
        now = 290_000_000_000L
        val h = home.start(PerformanceStage.HOME_ENTRY_READY)
        now += 1_500_000_000L
        assertTrue(home.finish(h)); assertTrue(activity.finish(a))
        val rows = recorder.snapshot().associateBy { it.stage }
        assertEquals(291500L, rows.getValue(PerformanceStage.ACTIVITY_TO_HOME_WALL).lastMs)
        assertEquals(1500L, rows.getValue(PerformanceStage.HOME_ENTRY_READY).lastMs)
        assertFalse(rows.containsKey(PerformanceStage.ACTIVITY_HOME))
    }
    @Test fun cancelledForegroundHomeDoesNotIncludeTimeSpentOnAnotherScreen() {
        var now = 0L; val recorder = PerformanceRecorder { now }; val home = PerformanceSpans(recorder)
        val first = home.start(PerformanceStage.HOME_ENTRY_READY)
        now = 250_000_000L; home.finish(first, PerformanceOutcome.CANCELLED)
        now = 290_000_000_000L
        val next = home.start(PerformanceStage.HOME_ENTRY_READY)
        now += 800_000_000L; home.finish(next)
        val result = recorder.snapshot().single()
        assertEquals(1, result.complete); assertEquals(1, result.cancelled)
        assertEquals(800L, result.p50Ms)
    }
}
