package mnstudio.apps.mnstreamx.domain.caption

import mnstudio.apps.mnstreamx.domain.model.*
import org.junit.Assert.*
import org.junit.Test

class CaptionMemoryPressureTest {
    private fun reading(freeMb: Long, low: Boolean) = CaptionResourcePolicy.memory(
        CaptionResourcePolicy.LOCAL_WARM, freeMb * CaptionResourcePolicy.MIB,
        64 * CaptionResourcePolicy.MIB, low, reserveSystemHeadroom = true)

    @Test fun criticalTrimAndLowMemoryCallbackCanArriveAfterMemoryHasRecovered() {
        for (level in listOf(null, 5, 10, 15, 20, 40, 60, 80)) {
            val report = CaptionMemoryPressure.callbackProgress(reading(615, false), level, null)
            assertEquals("level=$level", CaptionStatus.LISTENING, report.status)
            assertEquals(615L, report.availableMb)
            assertEquals(64L, report.systemThresholdMb)
            assertEquals(level, report.trimLevel)
        }
    }

    @Test fun systemPressureAndInsufficientHeadroomStillPauseCaptionWork() {
        for (level in listOf(null, 10, 15, 80)) {
            val pressure = CaptionMemoryPressure.callbackProgress(reading(615, true), level, null)
            val nearFloor = CaptionMemoryPressure.callbackProgress(reading(100, false), level, null)
            assertEquals(CaptionStatus.MEMORY_PRESSURE, pressure.status)
            assertEquals(CaptionStatus.LOW_MEMORY, nearFloor.status)
            assertTrue(CaptionMemoryPressure.canRecover(pressure))
            assertTrue(CaptionMemoryPressure.canRecover(nearFloor))
        }
    }

    @Test fun reportsContainTheDecisionTimeMemoryAndTheCallbackOrigin() {
        CaptionDiagnosticJournal.clear()
        try {
            val check = CaptionResourceCheck(false, CaptionStatus.MEMORY_PRESSURE,
                130, 288, CaptionStage.SPEECH, 160, systemLowMemory = true)
            val progress = CaptionMemoryPressure.progress(check, CaptionMemoryOrigin.TRIM, 80)
            CaptionMemoryPressure.record(progress, "stop")
            val report = CaptionDiagnosticJournal.snapshot().joinToString("\n")
            assertTrue(report.contains("source=TRIM,action=stop,level=80"))
            assertTrue(report.contains("free=130,required=288"))
            assertTrue(report.contains("threshold=160,stage=SPEECH"))
            assertEquals(CaptionMemoryOrigin.TRIM, progress.memoryOrigin)
            assertEquals(80, progress.trimLevel)
            assertEquals(true, progress.systemLowMemory)
            val bytes = java.io.ByteArrayOutputStream()
            java.io.ObjectOutputStream(bytes).use { it.writeObject(CaptionPipelineState(progress)) }
            val restored = java.io.ObjectInputStream(bytes.toByteArray().inputStream()).use {
                it.readObject() as CaptionPipelineState
            }
            assertEquals(progress, restored.progress)
        } finally { CaptionDiagnosticJournal.clear() }
    }
}