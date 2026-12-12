package mnstudio.apps.mnstreamx.data.caption.root

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import mnstudio.apps.mnstreamx.data.caption.direct.DirectLabPolicy
import mnstudio.apps.mnstreamx.domain.caption.ResidentActivationReason
import mnstudio.apps.mnstreamx.domain.caption.ResidentActivationSnapshot
import mnstudio.apps.mnstreamx.domain.caption.ResidentActivationState
import mnstudio.apps.mnstreamx.domain.model.CaptionLanguage
import mnstudio.apps.mnstreamx.domain.model.CaptionSettings
import mnstudio.apps.mnstreamx.domain.model.TranslationBackend
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Explicit opt-in after the synthetic control succeeds. This is eligibility for a live trial,
 * not a certificate of sustained performance or translation accuracy. Default is always off. */
internal class ResidentActivationException(val reason: ResidentActivationReason) : IllegalStateException(reason.name)

internal class ResidentLiveGate(private val root: File, private val buildCode: Long = 0) {
    private val flag get() = root.resolve("resident-live-v1.flag")
    private val token = "resident-live-v1:${DirectLabPolicy.REVISION}"
    private val validationPrefix = "resident-validation-v1:${DirectLabPolicy.REVISION}:$buildCode:"
    fun validationArmed(): Boolean = validationArmedAt() != null
    fun validationArmedAt(): Long? = runCatching {
        require(buildCode > 0 && flag.length() in 1..128)
        val value = flag.readText(Charsets.US_ASCII)
        require(value.startsWith(validationPrefix))
        val at = value.removePrefix(validationPrefix).toLong()
        at.takeIf { LiveAudioValidationPolicy.validArm(it, System.currentTimeMillis()) }
    }.getOrNull()

    // Activity and speech service can be in separate processes. Never delete a replacement
    // arm between comparing the timestamp and consuming the one-shot flag.
    private inline fun <T> updateFlag(change: () -> T): T {
        check(root.isDirectory || root.mkdirs() || root.isDirectory)
        return RandomAccessFile(root.resolve("resident-live-v1.lock"), "rw").use { file ->
            val lock = checkNotNull(file.channel.tryLock()) { "live-trial-busy" }
            try { change() } finally { lock.release() }
        }
    }
    fun validationIssue(checkActive: () -> Unit = {}) = LiveAudioValidationEvidence(root, buildCode).issue(checkActive)
    fun enabled(settings: CaptionSettings): Boolean =
        settings.translationBackend == TranslationBackend.OFFLINE_POLISH_VOSK &&
            settings.target == CaptionLanguage.ARABIC && runCatching {
                flag.length() in 1..128 && (flag.readText(Charsets.US_ASCII) == token || validationArmed())
            }.getOrDefault(false)

    private fun requireControl(condition: Boolean, reason: ResidentActivationReason) {
        if (!condition) throw ResidentActivationException(reason)
    }
    private fun report(mode: String, missing: ResidentActivationReason, invalid: ResidentActivationReason): JsonObject {
        val file = root.resolve("$mode.json")
        requireControl(file.isFile, missing)
        return try {
            require(file.length() in 1..65536)
            file.reader().use { JsonParser.parseReader(it).asJsonObject }.also {
                require(it["schema"].asInt == 1 && it["kind"].asString == "root-caption-lab" &&
                it["revision"].asString == DirectLabPolicy.REVISION && it["mode"].asString == mode &&
                it["status"].asString == "completed" && it["fresh_process"].asBoolean)
            }
        } catch (_: Exception) { throw ResidentActivationException(invalid) }
    }
    fun ready(): Boolean = issue() == ResidentActivationReason.NONE
    fun issue(): ResidentActivationReason = try { validate(); ResidentActivationReason.NONE }
        catch (e: ResidentActivationException) { e.reason }
        catch (_: Exception) { ResidentActivationReason.BUDGETED_CONTROL_INVALID }

    private fun validate() {
        val comparison = report("resident-control", ResidentActivationReason.RESIDENT_CONTROL_MISSING,
            ResidentActivationReason.RESIDENT_CONTROL_INVALID)
        requireControl(comparison["parity_with_serial"]?.asString == "passed", ResidentActivationReason.PARITY)
        val trial = report(RootLabMemoryProfile.BUDGETED_MODE, ResidentActivationReason.BUDGETED_CONTROL_MISSING,
            ResidentActivationReason.BUDGETED_CONTROL_INVALID)
        val limits = RootLabMemoryProfile.Limits.BUDGETED
        requireControl(trial["memory_profile"].asString == limits.name &&
            trial["rss_limit_kib"].asLong == limits.rssKiB && trial["pss_limit_kib"].asLong == limits.pssKiB,
            ResidentActivationReason.BUDGETED_CONTROL_INVALID)
        requireControl(trial["speech_input_completed"].asBoolean && trial["speech_model_loads"].asInt == 1 &&
            trial["missing_pcm_us"].asLong == 0L && trial["discontinuities"].asLong == 0L &&
            trial["utterance_queue_drops"].asLong == 0L, ResidentActivationReason.INPUT)
        val accepted = trial["translated_utterances"].asLong
        requireControl(accepted > 0 && accepted == trial["translation_attempts"].asLong &&
            trial["rejected_utterances"].asLong == 0L && trial["translation_outcome"].asString == "accepted" &&
            trial["audio_ms"].asLong >= 18000, ResidentActivationReason.TRANSLATION)
        val rtf = trial["combined_rtf"].asDouble
        requireControl(rtf.isFinite() && rtf > 0 && rtf <= 0.8, ResidentActivationReason.SPEED)
        requireControl(trial["process_hwm_kib"].asLong in 1..limits.rssKiB &&
            trial["peak_sampled_rss_kib"].asLong in 1..limits.rssKiB &&
            trial["peak_sampled_pss_kib"].asLong in 1..checkNotNull(limits.pssKiB), ResidentActivationReason.MEMORY)
        requireControl(root.resolve("shared-v1/shared.bin").isFile && root.resolve("shared-v1/vocab.bin").isFile,
            ResidentActivationReason.SHARED_STORE)
    }

    private fun record(state: ResidentActivationState, reason: ResidentActivationReason = ResidentActivationReason.NONE) =
        ResidentActivationRecord.write(root, ResidentActivationSnapshot(state, reason,
            System.currentTimeMillis().coerceIn(0, 9_999_999_999_999L), buildCode.coerceIn(0, 9_999_999_999_999L)))

    fun enable() = arm(issue(), token)
    fun enableValidation() = arm(validationIssue(), validationPrefix + System.currentTimeMillis())
    private fun arm(refusal: ResidentActivationReason, activationToken: String) = updateFlag {
        if (refusal != ResidentActivationReason.NONE) {
            // A refused request must not leave an earlier one-shot activation armed.
            check(!flag.exists() || flag.delete()) { "cannot-disable-live-trial" }
            runCatching { record(ResidentActivationState.REFUSED, refusal) }
            throw ResidentActivationException(refusal)
        }
        val pending = root.resolve("resident-live-v1.incoming")
        try {
            check(root.isDirectory || root.mkdirs())
            pending.outputStream().use { output -> output.write(activationToken.toByteArray(Charsets.US_ASCII)); output.fd.sync() }
            Files.move(pending.toPath(), flag.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            record(ResidentActivationState.ENABLED)
        } catch (_: Exception) {
            flag.delete()
            runCatching { record(ResidentActivationState.REFUSED, ResidentActivationReason.IO) }
            throw ResidentActivationException(ResidentActivationReason.IO)
        } finally { pending.delete() }
    }
    /** Consume before opening native owners. A native crash cannot leave an auto-restart loop armed. */
    fun consume(validation: Boolean = false, expectedArmMs: Long? = if (validation) validationArmedAt() else null) = updateFlag {
        check(if (validation) expectedArmMs != null && validationArmedAt() == expectedArmMs
            else expectedArmMs == null && flag.length() in 1..128 && flag.readText(Charsets.US_ASCII) == token) {
            "live-trial-not-enabled"
        }
        Files.delete(flag.toPath())
        // The activation flag, not the optional diagnostic receipt, controls execution.
        runCatching { record(ResidentActivationState.CONSUMED) }
        Unit
    }
    fun disable(legacyOnly: Boolean = false) = updateFlag {
        if (legacyOnly && !(flag.length() in 1..128 && flag.readText(Charsets.US_ASCII) == token))
            return@updateFlag
        check(!flag.exists() || flag.delete()) { "cannot-disable-live-trial" }
        runCatching { record(ResidentActivationState.DISABLED) }
        Unit
    }
}
