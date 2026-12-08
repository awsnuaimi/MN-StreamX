package mnstudio.apps.mnstreamx.data.caption.direct

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OnnxTensorLike
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import mnstudio.apps.mnstreamx.data.caption.MarianGreedySelection
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.LongBuffer

/** Host-only JNI audit of actual decoder buffers against ordinary outputs.
 * Token IDs come from the verified model's tokenizer. No Android/Vosk timing is claimed. */
internal object DecoderBufferAudit {
    data class Job(val polish: String, val ids: LongArray)
    data class Input(val vocabulary: Int, val pad: Long, val start: Long, val eos: Long, val samples: List<Job>)
    data class Decoded(val ids: List<Long>, val ended: Boolean, val rejected: Boolean, val steps: Int)
    data class Measurement(val mode: String, val elapsedMs: Double, val javaAllocatedBytes: Long,
        val samples: List<Decoded>)
    private val env = OrtEnvironment.getEnvironment()
    private fun tensor(ids: LongArray) = OnnxTensor.createTensor(env, LongBuffer.wrap(ids), longArrayOf(1, ids.size.toLong()))
    private fun value(result: OrtSession.Result, name: String) = result.get(name).get() as OnnxTensor
    private fun decode(sessions: Map<String, OrtSession>, input: Input, ids: LongArray,
        buffers: DirectDecoderBuffers?): Decoded {
        val history = mutableListOf<Long>()
        val guard = MarianGreedySelection.RepetitionGuard()
        var ended = false; var steps = 0
        var first: OrtSession.Result? = null; var past: OrtSession.Result? = null
        tensor(LongArray(ids.size) { 1 }).use { mask ->
            try {
                tensor(ids).use { tokens ->
                    sessions.getValue("encoder_model.onnx").run(mapOf("input_ids" to tokens, "attention_mask" to mask)).use { encoded ->
                        fun step(firstToken: Boolean) {
                            val session = sessions.getValue(if (firstToken) "decoder_model.onnx" else "decoder_with_past_model.onnx")
                            val feed = hashMapOf<String, OnnxTensorLike>("encoder_attention_mask" to mask)
                            if (firstToken) feed["encoder_hidden_states"] = value(encoded, "last_hidden_state")
                            else for (name in session.inputNames.filter { it.startsWith("past_key_values.") }) {
                                feed[name] = value(checkNotNull(if (name.contains(".encoder.")) first else past),
                                    name.replaceFirst("past_key_values.", "present."))
                            }
                            val id = history.lastOrNull() ?: input.start
                            val result: OrtSession.Result
                            val choice: MarianGreedySelection.Choice
                            if (buffers != null) {
                                val decoded = buffers.run(session, feed, id, input.pad, input.start, history)
                                result = decoded.result; choice = decoded.choice
                            } else {
                                result = tensor(longArrayOf(id)).use { token ->
                                    feed["input_ids"] = token
                                    session.run(feed)
                                }
                                try {
                                    choice = MarianGreedySelection.choose(value(result, "logits").floatBuffer,
                                        input.vocabulary, input.pad, input.start, history)
                                } catch (e: Throwable) { result.close(); throw e }
                            }
                            val old = past
                            if (firstToken) first = result
                            past = result
                            if (old != null && old !== first) old.close()
                            steps++; guard.observe(choice)
                            if (!guard.rejected) {
                                if (choice.token == input.eos) ended = true else history += choice.token
                            }
                        }
                        step(true)
                        val limit = DirectLabPolicy.tokenLimit(ids.size)
                        while (!ended && !guard.rejected && history.size < limit) step(false)
                    }
                }
            } finally {
                try { if (past !== first) past?.close() } finally { first?.close() }
            }
        }
        return Decoded(history.toList(), ended, guard.rejected, steps)
    }
    @JvmStatic fun main(args: Array<String>) {
        require(args.size == 4) { "model-folder inputs.json report.json rounds" }
        val folder = File(args[0]); DirectLabBundle.verify(folder)
        val input = File(args[1]).reader().use { Gson().fromJson(it, Input::class.java) }
        require(input.vocabulary == 65001 && input.samples.size in 1..30)
        val rounds = args[3].toInt(); require(rounds in 1..5)
        val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
        if (bean?.isThreadAllocatedMemorySupported == true) bean.isThreadAllocatedMemoryEnabled = true
        fun allocated(): Long = if (bean?.isThreadAllocatedMemoryEnabled == true)
            bean.currentThreadAllocatedBytes else -1
        val sessions = linkedMapOf<String, OrtSession>()
        val measurements = mutableListOf<Measurement>()
        OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(1); options.setInterOpNumThreads(1)
            options.setCPUArenaAllocator(false); options.setMemoryPatternOptimization(false)
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT)
            options.addConfigEntry("session.disable_prepacking", "1")
            options.addConfigEntry("session.intra_op.allow_spinning", "0")
            options.addConfigEntry("session.inter_op.allow_spinning", "0")
            try {
                for (name in DirectLabPolicy.graphs.keys) sessions[name] = env.createSession(folder.resolve(name).absolutePath, options)
                // Warm the same model/session code before the interleaved comparison.
                decode(sessions, input, input.samples.first().ids, null)
                DirectDecoderBuffers(env, input.vocabulary).use { buffers ->
                    decode(sessions, input, input.samples.first().ids, buffers)
                    repeat(rounds) { round ->
                        val order = if (round % 2 == 0) listOf(false, true) else listOf(true, false)
                        for (reuse in order) {
                            val startBytes = allocated(); val began = System.nanoTime()
                            val results = input.samples.map { decode(sessions, input, it.ids, if (reuse) buffers else null) }
                            val elapsed = (System.nanoTime() - began) / 1_000_000.0
                            val endBytes = allocated()
                            val row = Measurement(if (reuse) "reused" else "baseline", elapsed,
                                if (startBytes >= 0 && endBytes >= startBytes) endBytes-startBytes else -1, results)
                            measurements += row
                            System.err.println("${row.mode}: ${row.elapsedMs} ms, ${row.javaAllocatedBytes} Java bytes")
                        }
                    }
                }
            } finally { sessions.values.toList().asReversed().forEach { it.close() } }
        }
        val reference = measurements.first().samples
        check(measurements.all { it.samples == reference }) { "decoder-token-or-rejection-mismatch" }
        val report = linkedMapOf<String, Any>("schema" to 1, "kind" to "mnx-decoder-buffer-audit",
            "status" to "host-token-parity-passed", "onnx" to "1.23.2", "revision" to DirectLabPolicy.REVISION,
            "decoder_io_policy" to DirectDecoderBuffers.POLICY, "all_tokens_and_rejections_equal" to true,
            "rounds" to rounds, "jobs" to input.samples.size, "runs" to measurements,
            "playback_tested" to false, "live_audio_tested" to false, "android_tested" to false,
            "shared_weight_runtime_tested" to false, "weights_changed" to false,
            "limits" to listOf("Linux x86_64 JNI only; no TV speed guarantee.",
                "Java allocation counters exclude native allocations and do not measure RSS/PSS.",
                "Same already-loaded original graph sessions; no shared-weight paging, Vosk or playback.",
                "Sequential input jobs; not the Android grouped pipeline or a steady-state live benchmark.",
                "Equal tokens retain existing semantic/grammar errors; this is not a quality improvement."))
        File(args[2]).writeText(GsonBuilder().setPrettyPrinting().create().toJson(report)+"\n")
    }
}