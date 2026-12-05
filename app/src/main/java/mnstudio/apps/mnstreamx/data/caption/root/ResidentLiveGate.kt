package mnstudio.apps.mnstreamx.data.caption.root

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import mnstudio.apps.mnstreamx.data.caption.direct.DirectLabPolicy
import mnstudio.apps.mnstreamx.domain.model.CaptionLanguage
import mnstudio.apps.mnstreamx.domain.model.CaptionSettings
import mnstudio.apps.mnstreamx.domain.model.TranslationBackend
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Explicit opt-in after the synthetic control succeeds. This is eligibility for a live trial,
 * not a certificate of sustained performance or translation accuracy. Default is always off. */
internal class ResidentLiveGate(private val root: File) {
    private val flag get() = root.resolve("resident-live-v1.flag")
    private val token = "resident-live-v1:${DirectLabPolicy.REVISION}"
    fun enabled(settings: CaptionSettings): Boolean =
        settings.translationBackend == TranslationBackend.OFFLINE_POLISH_VOSK &&
            settings.target == CaptionLanguage.ARABIC && runCatching {
                flag.length() in 1..128 && flag.readText(Charsets.US_ASCII) == token
            }.getOrDefault(false)

    private fun report(mode: String): JsonObject {
        val file = root.resolve("$mode.json")
        require(file.length() in 1..65536)
        return file.reader().use { JsonParser.parseReader(it).asJsonObject }.also {
            require(it["schema"].asInt == 1 && it["kind"].asString == "root-caption-lab" &&
                it["revision"].asString == DirectLabPolicy.REVISION && it["mode"].asString == mode &&
                it["status"].asString == "completed" && it["fresh_process"].asBoolean)
        }
    }
    fun ready(): Boolean = runCatching {
        require(report("resident-control")["parity_with_serial"].asString == "passed")
        val trial = report(RootLabMemoryProfile.BUDGETED_MODE)
        val limits = RootLabMemoryProfile.Limits.BUDGETED
        require(trial["memory_profile"].asString == limits.name &&
            trial["rss_limit_kib"].asLong == limits.rssKiB && trial["pss_limit_kib"].asLong == limits.pssKiB)
        require(trial["speech_input_completed"].asBoolean && trial["speech_model_loads"].asInt == 1 &&
            trial["missing_pcm_us"].asLong == 0L && trial["discontinuities"].asLong == 0L &&
            trial["utterance_queue_drops"].asLong == 0L && trial["rejected_utterances"].asLong == 0L)
        val accepted = trial["translated_utterances"].asLong
        require(accepted > 0 && accepted == trial["translation_attempts"].asLong &&
            trial["translation_outcome"].asString == "accepted" && trial["audio_ms"].asLong >= 18000)
        val rtf = trial["combined_rtf"].asDouble
        require(rtf.isFinite() && rtf > 0 && rtf <= 0.8)
        require(trial["process_hwm_kib"].asLong in 1..limits.rssKiB &&
            trial["peak_sampled_rss_kib"].asLong in 1..limits.rssKiB &&
            trial["peak_sampled_pss_kib"].asLong in 1..checkNotNull(limits.pssKiB))
        require(root.resolve("shared-v1/shared.bin").isFile && root.resolve("shared-v1/vocab.bin").isFile)
        true
    }.getOrDefault(false)

    fun enable() {
        check(ready()) { "complete-budgeted-control-first" }
        check(root.isDirectory || root.mkdirs())
        val pending = root.resolve("resident-live-v1.incoming")
        try {
            pending.outputStream().use { output -> output.write(token.toByteArray(Charsets.US_ASCII)); output.fd.sync() }
            Files.move(pending.toPath(), flag.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { pending.delete() }
    }
    /** Consume before opening native owners. A native crash cannot leave an auto-restart loop armed. */
    fun consume() {
        check(flag.length() in 1..128 && flag.readText(Charsets.US_ASCII) == token) { "live-trial-not-enabled" }
        Files.delete(flag.toPath())
    }
    fun disable() { check(!flag.exists() || flag.delete()) { "cannot-disable-live-trial" } }
}