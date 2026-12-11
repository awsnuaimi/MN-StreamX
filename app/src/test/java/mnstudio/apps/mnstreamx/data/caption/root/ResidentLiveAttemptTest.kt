package mnstudio.apps.mnstreamx.data.caption.root

import com.google.gson.JsonParser
import mnstudio.apps.mnstreamx.domain.caption.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ResidentLiveAttemptTest {
    @get:Rule val folder = TemporaryFolder()
    private val file get() = folder.root.resolve(ResidentLiveAttempt.FILE_NAME)
    private fun com.google.gson.JsonObject.removeV3Fields() {
        listOf("speechMs", "textMs", "deadlineKind", "deadlineValue", "deadlineLimit").forEach(::remove)
    }
    @Test fun boundedSegmentationCountersSurviveTerminalSaveAndLegacySchemaFourRemainsReadable() {
        ResidentLiveAttempt(file, liveValidation = true).apply {
            begin(); consumed(); audioStarted()
            segmentation(RootSpeechStream.Segmentation(2, 1, 3, 1, 6100, 2))
            end(ResidentTrialPhase.STOPPED, ResidentTrialReason.LAG)
        }
        val saved = checkNotNull(ResidentLiveAttempt.read(file))
        assertTrue(saved.segmentationBounded); assertEquals(3L, saved.forcedCuts)
        assertEquals(1L, saved.forcedEmpty); assertEquals(6100L, saved.maxUtteranceMs)
        assertEquals(2L, saved.timestampRepairs); assertEquals(2L, saved.naturalCuts)
        val json = JsonParser.parseString(file.readText()).asJsonObject
        val row = json["record"].asJsonObject
        row.addProperty("forcedEmpty", 4); file.writeText(json.toString())
        assertNull(ResidentLiveAttempt.read(file))
        json.addProperty("schema", 4)
        listOf("segmentationBounded", "naturalCuts", "acousticCuts", "forcedCuts", "forcedEmpty",
            "maxUtteranceMs", "timestampRepairs").forEach(row::remove)
        file.writeText(json.toString())
        val legacy = checkNotNull(ResidentLiveAttempt.read(file))
        assertTrue(legacy.liveValidation); assertFalse(legacy.segmentationBounded)
    }
    @Test fun timingAndTheFailedLagValueSurviveWhenTheLastAcceptedCueWasStillWithinBudget() {
        ResidentLiveAttempt(file, buildCode = 136801).apply {
            begin(); consumed(); audioStarted()
            metrics(ContinuousCaptionScheduler.Metrics(12000, 1, 1, 0, 0, 0, 0, 5461, 3601, 7000, 1400))
            deadline(CaptionDeadlineException(mnstudio.apps.mnstreamx.domain.model.CaptionStage.LAG,
                4250, 4000, CaptionDeadlineKind.MEDIA_AGE))
            end(ResidentTrialPhase.STOPPED, ResidentTrialReason.LAG)
        }
        val saved = checkNotNull(ResidentLiveAttempt.read(file))
        assertEquals(3601L, saved.endAgeMs); assertEquals(4250L, saved.deadlineValue)
        assertEquals(4000L, saved.deadlineLimit); assertEquals(CaptionDeadlineKind.MEDIA_AGE, saved.deadlineKind)
        assertEquals(7000L, saved.speechMs); assertEquals(1400L, saved.textMs)
    }
    @Test fun schemaTwoDoesNotInventTheCauseOrTimingOfAnOldLagStop() {
        ResidentLiveAttempt(file, buildCode = 136701).apply { begin(); consumed() }
        val json = JsonParser.parseString(file.readText()).asJsonObject
        json.addProperty("schema", 2); json["record"].asJsonObject.removeV3Fields()
        file.writeText(json.toString())
        val saved = checkNotNull(ResidentLiveAttempt.read(file))
        assertEquals(136701L, saved.buildCode); assertTrue(saved.consumed)
        assertEquals(CaptionDeadlineKind.NONE, saved.deadlineKind)
        assertEquals(0L, saved.speechMs); assertEquals(0L, saved.textMs)
    }
    @Test fun privateDeadlineCategoriesAndNonNumericValuesAreRejected() {
        ResidentLiveAttempt(file).begin(); val original = file.readText()
        val json = JsonParser.parseString(original).asJsonObject
        json["record"].asJsonObject.addProperty("deadlineKind", "private dialogue")
        file.writeText(json.toString()); assertNull(ResidentLiveAttempt.read(file))
        file.writeText(original.replace("\"deadlineValue\":0", "\"deadlineValue\":1.5"))
        assertNull(ResidentLiveAttempt.read(file))
    }
    @Test fun aNoAudioStopPersistsWithoutInventingARecognitionOrMemoryFailure() {
        ResidentLiveAttempt(file, buildCode = 136501).apply {
            begin(); consumed(); stage(ResidentTrialStage.WAIT_AUDIO)
            end(ResidentTrialPhase.STOPPED, ResidentTrialReason.AUDIO_WAIT)
        }
        val saved = checkNotNull(ResidentLiveAttempt.read(file))
        assertEquals(ResidentTrialReason.AUDIO_WAIT, saved.reason)
        assertEquals(ResidentTrialStage.WAIT_AUDIO, saved.stage)
        assertFalse(saved.pcm); assertEquals(0L, saved.attempts)
        assertEquals(ResidentTrialRefusal.NONE, saved.refusal)
    }
    @Test fun theBuildAndTypedCancellationAreDurableWithoutPrivateExceptionText() {
        ResidentLiveAttempt(file, buildCode = 136301).apply {
            begin(); consumed(); stage(ResidentTrialStage.TEXT_LOAD)
            end(ResidentTrialPhase.CANCELLED, ResidentTrialReason.CANCELLED, CaptionStopOrigin.MEDIA_MISMATCH)
        }
        val saved = checkNotNull(ResidentLiveAttempt.read(file))
        assertEquals(136301L, saved.buildCode)
        assertEquals(CaptionStopOrigin.MEDIA_MISMATCH, saved.stopOrigin)
        assertFalse(saved.pcm); assertEquals(0L, saved.attempts)
    }
    @Test fun schemaOneReceiptsRemainReadableAndCannotInventAnOriginOrBuild() {
        ResidentLiveAttempt(file, buildCode = 136301).apply { begin(); consumed() }
        val json = JsonParser.parseString(file.readText()).asJsonObject
        json.addProperty("schema", 1)
        json["record"].asJsonObject.apply { remove("buildCode"); remove("stopOrigin"); removeV3Fields() }
        file.writeText(json.toString())
        val saved = checkNotNull(ResidentLiveAttempt.read(file))
        assertTrue(saved.consumed); assertEquals(0L, saved.buildCode)
        assertEquals(CaptionStopOrigin.UNKNOWN, saved.stopOrigin)
    }
    @Test fun unknownCancellationCategoriesCannotSmuggleArbitraryTextIntoTheReport() {
        ResidentLiveAttempt(file).begin()
        val json = JsonParser.parseString(file.readText()).asJsonObject
        json["record"].asJsonObject.addProperty("stopOrigin", "private provider message")
        file.writeText(json.toString())
        assertNull(ResidentLiveAttempt.read(file))
    }
    @Test fun startupMemoryFailureSurvivesCounterResetAndAFreshReader() {
        var time = 0L
        val attempt = ResidentLiveAttempt(file, { time }, { 1796432400000 })
        attempt.begin(); attempt.consumed(); attempt.stage(ResidentTrialStage.VOICE_LOAD)
        attempt.memory(375736, 378760, 261797, "projected-rss")
        time = 3000
        attempt.end(ResidentTrialPhase.STOPPED, ResidentTrialReason.MEMORY)
        CaptionDiagnosticJournal.clear()
        val saved = checkNotNull(ResidentLiveAttempt.read(file))
        assertEquals(ResidentTrialPhase.STOPPED, saved.phase)
        assertEquals(ResidentTrialStage.VOICE_LOAD, saved.stage)
        assertEquals(ResidentTrialRefusal.PROJECTED_RSS, saved.refusal)
        assertTrue(saved.consumed); assertFalse(saved.pcm); assertEquals(0L, saved.audioMs)
        assertEquals(3000L, saved.elapsedMs)
    }
    @Test fun cancellationBeforeAudioAndCancellationDuringAudioRemainDistinguishable() {
        val first = ResidentLiveAttempt(file)
        first.begin(); first.consumed(); first.end(ResidentTrialPhase.CANCELLED, ResidentTrialReason.CANCELLED)
        assertFalse(checkNotNull(ResidentLiveAttempt.read(file)).pcm)
        val second = ResidentLiveAttempt(file)
        second.begin(); second.consumed(); second.audioStarted()
        second.metrics(ContinuousCaptionScheduler.Metrics(8000, 3, 2, 1, 0, 0, 0, 3500, 1000))
        second.end(ResidentTrialPhase.CANCELLED, ResidentTrialReason.CANCELLED)
        val saved = checkNotNull(ResidentLiveAttempt.read(file))
        assertTrue(saved.pcm); assertEquals(8000L, saved.audioMs); assertEquals(2L, saved.accepted)
    }
    @Test fun interruptedProcessRetainsItsLastKnownPhaseWithoutClaimingACrashCause() {
        ResidentLiveAttempt(file).apply { begin(); consumed(); stage(ResidentTrialStage.TEXT_LOAD) }
        val saved = checkNotNull(ResidentLiveAttempt.read(file))
        assertEquals(ResidentTrialPhase.STARTING, saved.phase)
        assertEquals(ResidentTrialReason.NONE, saved.reason)
        assertEquals(ResidentTrialStage.TEXT_LOAD, saved.stage)
    }
    @Test fun ordinaryMetricUpdatesAreThrottledButTerminalStateIsAlwaysFlushed() {
        var time = 0L
        val attempt = ResidentLiveAttempt(file, { time }, { 0 })
        attempt.begin(); attempt.audioStarted()
        val original = file.readText()
        repeat(30) {
            time += 100
            attempt.metrics(ContinuousCaptionScheduler.Metrics(it * 100L, 2, 1, 0, 0, 0, 0, 0, 0))
        }
        assertEquals(original, file.readText())
        attempt.end(ResidentTrialPhase.FINISHED, ResidentTrialReason.NONE)
        assertEquals(2900L, checkNotNull(ResidentLiveAttempt.read(file)).audioMs)
    }
    @Test fun malformedPrivateOrOversizedContentIsNeverImported() {
        ResidentLiveAttempt(file).begin()
        val original = file.readText()
        val json = JsonParser.parseString(original).asJsonObject
        json["record"].asJsonObject.addProperty("dialogue", "private dialogue")
        file.writeText(json.toString()); assertNull(ResidentLiveAttempt.read(file))
        file.writeText(original.replace("STARTING", "PRIVATE")); assertNull(ResidentLiveAttempt.read(file))
        file.writeText("x".repeat(9000)); assertNull(ResidentLiveAttempt.read(file))
    }
    @Test fun badNumbersAndBooleansAreRejectedInsteadOfCoerced() {
        ResidentLiveAttempt(file).begin()
        val original = file.readText()
        for (replacement in listOf("-1", "1.5", "\"private\"")) {
            file.writeText(original.replace("\"audioMs\":0", "\"audioMs\":$replacement"))
            assertNull(ResidentLiveAttempt.read(file))
        }
        file.writeText(original.replace("\"pcm\":false", "\"pcm\":\"true\""))
        assertNull(ResidentLiveAttempt.read(file))
    }
    @Test fun failureToWriteDiagnosticsDoesNotStopInference() {
        val blocked = folder.newFile("blocked")
        ResidentLiveAttempt(blocked.resolve("receipt.json")).apply {
            begin(); consumed(); audioStarted(); end(ResidentTrialPhase.STOPPED, ResidentTrialReason.LAG)
        }
        assertFalse(blocked.resolve("receipt.json").exists())
    }
}
