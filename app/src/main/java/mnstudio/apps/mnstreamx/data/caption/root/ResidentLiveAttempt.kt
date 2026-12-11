package mnstudio.apps.mnstreamx.data.caption.root

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import mnstudio.apps.mnstreamx.data.caption.direct.DirectLabPolicy
import mnstudio.apps.mnstreamx.domain.caption.ContinuousCaptionScheduler
import mnstudio.apps.mnstreamx.domain.caption.ResidentTrialPhase
import mnstudio.apps.mnstreamx.domain.caption.ResidentTrialReason
import mnstudio.apps.mnstreamx.domain.caption.ResidentTrialRefusal
import mnstudio.apps.mnstreamx.domain.caption.ResidentTrialSnapshot
import mnstudio.apps.mnstreamx.domain.caption.ResidentTrialStage
import mnstudio.apps.mnstreamx.domain.caption.CaptionStopOrigin
import mnstudio.apps.mnstreamx.domain.caption.CaptionDeadlineException
import mnstudio.apps.mnstreamx.domain.caption.CaptionDeadlineKind
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale

/** One small atomic receipt, independent of service/IPC counter resets. No dialogue or exception text.
 * Writes run on inference workers, at most once per 4s except transitions/terminal results.
 * A diagnostic write failure must never change playback or inference outcomes. */
internal class ResidentLiveAttempt(private val file: File,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    wall: () -> Long = System::currentTimeMillis, buildCode: Long = 0, liveValidation: Boolean = false) {
    private val started = now()
    private var lastSave: Long? = null
    private var value = ResidentTrialSnapshot(ResidentTrialPhase.STARTING, ResidentTrialStage.CONTROLS, wall(),
        buildCode = buildCode.coerceIn(0, MAX_NUMBER), liveValidation = liveValidation,
        segmentationBounded = liveValidation)
    @Synchronized fun begin() = save(true)
    @Synchronized fun consumed() { value = value.copy(consumed = true); save(true) }
    @Synchronized fun stage(stage: ResidentTrialStage) { value = value.copy(stage = stage); save(true) }
    @Synchronized fun audioStarted() {
        if (value.pcm) return
        value = value.copy(pcm = true, phase = ResidentTrialPhase.AUDIO, stage = ResidentTrialStage.INFERENCE)
        save(true)
    }
    @Synchronized fun metrics(metrics: ContinuousCaptionScheduler.Metrics) {
        value = value.copy(audioMs = metrics.audioMs, attempts = metrics.attempts, accepted = metrics.accepted,
            rejected = metrics.rejected, queueDrops = metrics.queueDrops, resets = metrics.resets,
            missingMs = metrics.missingMs, startAgeMs = metrics.startAgeMs, endAgeMs = metrics.endAgeMs,
            speechMs = metrics.speechMs, textMs = metrics.textMs)
        save()
    }
    @Synchronized fun segmentation(stats: RootSpeechStream.Segmentation) {
        if (!value.segmentationBounded) return
        value = value.copy(naturalCuts = stats.natural, acousticCuts = stats.acoustic,
            forcedCuts = stats.forced, forcedEmpty = stats.forcedEmpty,
            maxUtteranceMs = stats.maxUtteranceMs, timestampRepairs = stats.timestampRepairs)
        save()
    }
    @Synchronized fun deadline(error: CaptionDeadlineException) {
        value = value.copy(deadlineKind = error.kind, deadlineValue = error.elapsedMillis.coerceIn(0, MAX_NUMBER),
            deadlineLimit = error.budgetMillis.coerceIn(0, MAX_NUMBER))
        save(true)
    }
    @Synchronized fun memory(rss: Long, hwm: Long, pss: Long, refusal: String?) {
        val reason = refusal?.let {
            ResidentTrialRefusal.entries.firstOrNull { entry -> entry.name == it.replace('-', '_').uppercase(Locale.ROOT) }
        } ?: ResidentTrialRefusal.NONE
        value = value.copy(rssKiB = maxOf(value.rssKiB, rss), hwmKiB = maxOf(value.hwmKiB, hwm),
            peakPssKiB = maxOf(value.peakPssKiB, pss), refusal = reason)
        save(reason != ResidentTrialRefusal.NONE)
    }
    @Synchronized fun end(phase: ResidentTrialPhase, reason: ResidentTrialReason,
        origin: CaptionStopOrigin = CaptionStopOrigin.UNKNOWN) {
        require(phase in setOf(ResidentTrialPhase.STOPPED, ResidentTrialPhase.CANCELLED, ResidentTrialPhase.FINISHED))
        value = value.copy(phase = phase, reason = reason, stopOrigin = origin); save(true)
    }
    private fun save(force: Boolean = false) {
        val time = now()
        val previous = lastSave
        if (!force && previous != null && time >= previous && time - previous < 4000) return
        lastSave = time
        value = value.copy(elapsedMs = (time - started).coerceIn(0, MAX_NUMBER))
        val pending = File(file.parentFile, file.name + ".incoming")
        try {
            val parent = checkNotNull(file.parentFile)
            check(parent.isDirectory || parent.mkdirs())
            val json = JsonObject().apply {
                addProperty("schema", if (value.segmentationBounded) 5 else if (value.liveValidation) 4 else 3); addProperty("revision", DirectLabPolicy.REVISION)
                val row = Gson().toJsonTree(value).asJsonObject
                if (!value.liveValidation) row.remove("liveValidation")
                if (!value.segmentationBounded) (segmentationNumbers + "segmentationBounded").forEach(row::remove)
                add("record", row)
            }
            pending.outputStream().use { output ->
                output.write(json.toString().toByteArray(Charsets.UTF_8)); output.fd.sync()
            }
            Files.move(pending.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) { /* Observability cannot stop captions. */ }
        finally { pending.delete() }
    }
    companion object {
        const val FILE_NAME = "resident-live-last.json"
        private const val MAX_NUMBER = 999_999_999_999L
        private val numbers = setOf("elapsedMs", "audioMs", "attempts", "accepted", "rejected", "queueDrops", "resets",
            "missingMs", "startAgeMs", "endAgeMs", "rssKiB", "hwmKiB", "peakPssKiB")
        private val segmentationNumbers = setOf("naturalCuts", "acousticCuts", "forcedCuts", "forcedEmpty",
            "maxUtteranceMs", "timestampRepairs")
        fun read(file: File): ResidentTrialSnapshot? = runCatching {
            require(file.length() in 1..8192)
            val root = file.reader().use { JsonParser.parseReader(it).asJsonObject }
            val schema = root["schema"].asJsonPrimitive
            require(root.keySet() == setOf("schema", "revision", "record") && schema.isNumber && schema.asString in setOf("1", "2", "3", "4", "5") &&
                root["revision"].asString == DirectLabPolicy.REVISION)
            val row = root["record"].asJsonObject
            val v2 = schema.asInt >= 2; val v3 = schema.asInt >= 3
            val timing = if (v3) setOf("speechMs", "textMs", "deadlineValue", "deadlineLimit") else emptySet()
            val v4 = schema.asInt >= 4; val v5 = schema.asInt >= 5
            val segmentation = if (v5) segmentationNumbers else emptySet()
            val extraNumbers = (if (v2) setOf("buildCode") else emptySet()) + timing + segmentation
            val extra = (if (v2) setOf("buildCode", "stopOrigin") else emptySet()) + timing +
                (if (v3) setOf("deadlineKind") else emptySet()) + (if (v4) setOf("liveValidation") else emptySet()) +
                segmentation + (if (v5) setOf("segmentationBounded") else emptySet())
            require(row.keySet() == numbers + setOf("phase", "stage", "reason", "refusal", "consumed", "pcm", "startedAtMs") + extra)
            for (name in numbers + "startedAtMs" + extraNumbers) {
                val item = row[name].asJsonPrimitive
                require(item.isNumber && item.asString.matches(Regex("[0-9]{1,13}")))
                require(item.asLong in 0..if (name == "startedAtMs") 4_102_444_800_000L else MAX_NUMBER)
            }
            require(row["consumed"].asJsonPrimitive.isBoolean && row["pcm"].asJsonPrimitive.isBoolean)
            if (v4) require(row["liveValidation"].asJsonPrimitive.isBoolean && row["liveValidation"].asBoolean)
            if (v5) {
                require(row["segmentationBounded"].asJsonPrimitive.isBoolean && row["segmentationBounded"].asBoolean)
                require(row["forcedEmpty"].asLong <= row["forcedCuts"].asLong)
            }
            ResidentTrialSnapshot(
                phase = ResidentTrialPhase.valueOf(row["phase"].asString),
                stage = ResidentTrialStage.valueOf(row["stage"].asString), startedAtMs = row["startedAtMs"].asLong,
                elapsedMs = row["elapsedMs"].asLong, reason = ResidentTrialReason.valueOf(row["reason"].asString),
                consumed = row["consumed"].asBoolean, pcm = row["pcm"].asBoolean,
                audioMs = row["audioMs"].asLong, attempts = row["attempts"].asLong,
                accepted = row["accepted"].asLong, rejected = row["rejected"].asLong,
                queueDrops = row["queueDrops"].asLong, resets = row["resets"].asLong, missingMs = row["missingMs"].asLong,
                startAgeMs = row["startAgeMs"].asLong, endAgeMs = row["endAgeMs"].asLong,
                rssKiB = row["rssKiB"].asLong, hwmKiB = row["hwmKiB"].asLong, peakPssKiB = row["peakPssKiB"].asLong,
                refusal = ResidentTrialRefusal.valueOf(row["refusal"].asString),
                buildCode = if (v2) row["buildCode"].asLong else 0,
                stopOrigin = if (v2) CaptionStopOrigin.valueOf(row["stopOrigin"].asString) else CaptionStopOrigin.UNKNOWN,
                speechMs = if (v3) row["speechMs"].asLong else 0, textMs = if (v3) row["textMs"].asLong else 0,
                deadlineKind = if (v3) CaptionDeadlineKind.valueOf(row["deadlineKind"].asString) else CaptionDeadlineKind.NONE,
                deadlineValue = if (v3) row["deadlineValue"].asLong else 0,
                deadlineLimit = if (v3) row["deadlineLimit"].asLong else 0,
                liveValidation = v4, segmentationBounded = v5,
                naturalCuts = if (v5) row["naturalCuts"].asLong else 0,
                acousticCuts = if (v5) row["acousticCuts"].asLong else 0,
                forcedCuts = if (v5) row["forcedCuts"].asLong else 0,
                forcedEmpty = if (v5) row["forcedEmpty"].asLong else 0,
                maxUtteranceMs = if (v5) row["maxUtteranceMs"].asLong else 0,
                timestampRepairs = if (v5) row["timestampRepairs"].asLong else 0)
        }.getOrNull()
    }
}
