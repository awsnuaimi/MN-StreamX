package mnstudio.apps.mnstreamx.domain.caption

import mnstudio.apps.mnstreamx.domain.model.*
import org.junit.Assert.*
import org.junit.Test

class CaptionMemoryPressureTest {
    @Test fun backgroundTrimDoesNotEndAHealthyActiveSession() {
        val healthy = CaptionResourceCheck(true, availableMb = 636, requiredMb = 288, systemThresholdMb = 160)
        for (level in listOf(5, 10, 20, 40, 60, 80)) {
            assertFalse("level=$level", CaptionMemoryPressure.stopOnTrim(level, healthy))
        }
        assertTrue(CaptionMemoryPressure.stopOnTrim(15, healthy))
    }

    @Test fun genuineMemoryPressureStillEndsTheSession() {
        val pressure = CaptionResourceCheck(false, CaptionStatus.MEMORY_PRESSURE,
            availableMb = 130, requiredMb = 288, systemThresholdMb = 160)
        val noHeadroom = pressure.copy(failure = CaptionStatus.LOW_MEMORY, availableMb = 200)
        for (level in listOf(5, 10, 15, 20, 40, 60, 80)) {
            assertTrue(CaptionMemoryPressure.stopOnTrim(level, pressure))
            assertTrue(CaptionMemoryPressure.stopOnTrim(level, noHeadroom))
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