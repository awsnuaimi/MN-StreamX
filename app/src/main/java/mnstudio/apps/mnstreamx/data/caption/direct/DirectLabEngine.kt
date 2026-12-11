package mnstudio.apps.mnstreamx.data.caption.direct

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OnnxTensorLike
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import mnstudio.apps.mnstreamx.data.caption.MappedCaptionSession
import mnstudio.apps.mnstreamx.data.caption.CaptionGraphSession
import mnstudio.apps.mnstreamx.data.caption.root.RootResidentRuntime
import mnstudio.apps.mnstreamx.data.caption.MarianVocabulary
import mnstudio.apps.mnstreamx.data.caption.root.CompactCaptionVocabulary
import mnstudio.apps.mnstreamx.data.caption.MarianGreedySelection
import mnstudio.apps.mnstreamx.data.caption.MarianModelConfig
import mnstudio.apps.mnstreamx.data.caption.MarianTokenizer
import java.io.File
import java.nio.LongBuffer

/** Independent histories and cache owners; graph lifetime comes from the serial or resident owner. */
internal class DirectLabEngine(private val folder: File,
    private val resident: RootResidentRuntime?, compact: MarianVocabulary?,
    private val profile: DirectWorkProfile?,
    private val graphFolder: File = folder,
    private val intraOpThreads: Int = 1,
    private val checkpoint: (String, Long) -> Unit) : AutoCloseable {
    constructor(folder: File, checkpoint: (String, Long) -> Unit) : this(folder, null, null, null, checkpoint = checkpoint)
    constructor(folder: File, resident: RootResidentRuntime?, compact: CompactCaptionVocabulary?,
        checkpoint: (String, Long) -> Unit) : this(folder, resident, compact, null, checkpoint = checkpoint)
    constructor(folder: File, profile: DirectWorkProfile, checkpoint: (String, Long) -> Unit) :
        this(folder, null, null, profile, checkpoint = checkpoint)
    constructor(folder: File, compact: MarianVocabulary, profile: DirectWorkProfile, checkpoint: (String, Long) -> Unit) :
        this(folder, null, compact, profile, checkpoint = checkpoint)
    private val config = MarianModelConfig.read(folder)
    private val env = OrtEnvironment.getEnvironment()
    private val codec = MarianTokenizer(folder, config, DirectLabPolicy.PREFIX, compact)
    private var decoderBuffers: DirectDecoderBuffers? = null

    private class State(val index: Int, val limit: Int, val mask: OnnxTensor) : AutoCloseable {
        val history = ArrayList<Long>()
        var encoded: OrtSession.Result? = null
        var first: OrtSession.Result? = null
        var past: OrtSession.Result? = null
        var ended = false
        val repetition = MarianGreedySelection.RepetitionGuard()
        val complete get() = ended || repetition.rejected
        override fun close() {
            try { if (past !== first) past?.close() } finally {
                try { first?.close() } finally {
                    try { encoded?.close() } finally { mask.close() }
                }
            }
        }
    }

    private fun tensor(ids: LongArray) = OnnxTensor.createTensor(env, LongBuffer.wrap(ids), longArrayOf(1, ids.size.toLong()))
    private fun value(result: OrtSession.Result, name: String) = result.get(name).orElseThrow {
        DirectEngineFailure(DirectEngineFault.OUTPUT_MISSING)
    } as? OnnxTensor ?: throw DirectEngineFailure(DirectEngineFault.OUTPUT_TYPE)

    // Only known native/decoder failures may request a serial retry. Resource guards,
    // deadlines, cancellation and callback failures must propagate unchanged.
    private inline fun <T> graphWork(block: () -> T): T = try { block() }
    catch (error: OrtException) {
        if (resident == null && graphFolder != folder && error.suppressed.isEmpty())
            throw DirectSharedGraphFailure(error)
        throw error
    } catch (error: DirectEngineFailure) {
        if (resident == null && graphFolder != folder && error.suppressed.isEmpty())
            throw DirectSharedGraphFailure(error)
        throw error
    }

    private fun open(name: String, extra: Long): CaptionGraphSession =
        profileWork(profile, DirectWorkProfile.Scope.MT_GRAPH_OPEN) {
            if (resident != null) resident.acquire(name) else {
                checkpoint("load:$name", extra)
                // Live callers are separately limited to qualified T1/T2; lab callers may test T3/T4.
                graphWork { MappedCaptionSession.open(env, graphFolder.resolve(name), intraOpThreads = intraOpThreads) }
            }
        }

    private fun step(session: OrtSession, state: State, first: Boolean,
        bindings: List<DirectCacheBindings.Binding> = emptyList()) {
        checkpoint(if (first) "first-token" else "cached-token", 24)
        val buffers = decoderBuffers ?: profileWork(profile, DirectWorkProfile.Scope.MT_BUFFER_SETUP) {
            DirectDecoderBuffers(env, config.vocabulary, profile)
        }.also { decoderBuffers = it }
        val feed = hashMapOf<String, OnnxTensorLike>("encoder_attention_mask" to state.mask)
        if (first) feed["encoder_hidden_states"] = value(state.encoded ?:
            throw DirectEngineFailure(DirectEngineFault.ENCODER_STATE), "last_hidden_state")
        else for (binding in bindings) {
            val owner = if (binding.fromFirst) state.first else state.past
            feed[binding.input] = value(owner ?: throw DirectEngineFailure(DirectEngineFault.CACHE_STATE), binding.output)
        }
        val decoded = graphWork { buffers.run(session, feed, state.history.lastOrNull() ?: config.start,
            config.pad, config.start, state.history) }
        val result = decoded.result
        val old = state.past
        if (first) state.first = result
        state.past = result
        if (old != null && old !== state.first) old.close()
        val choice = decoded.choice
        state.repetition.observe(choice)
        if (state.repetition.rejected) return
        val token = choice.token
        if (token == config.eos) state.ended = true else state.history.add(token)
    }

    fun translate(texts: List<String>, onRejected: ((Int, String) -> Unit)? = null,
        delivered: (Int, String, Long) -> Unit) {
        require(texts.size in 1..DirectLabPolicy.MAX_GROUP)
        val began = System.nanoTime()
        // Tokenize complete inputs before opening any graph. An over-budget
        // utterance is rejected independently, never truncated into a new meaning.
        val inputs = DirectTextInputs.prepare(texts, { text ->
            checkpoint("tokenize", 0)
            profileWork(profile, DirectWorkProfile.Scope.INPUT_TOKENIZE) { codec.encode(text) }
        }, onRejected)
        if (inputs.isEmpty()) { checkpoint("group-released", 0); return }
        val states = ArrayList<State>()
        try {
            open("encoder_model.onnx", 144).use { encoder ->
                for (prepared in inputs) {
                    checkpoint("encode", 24)
                    val ids = prepared.ids
                    val state = State(prepared.index, DirectLabPolicy.tokenLimit(ids.size), tensor(LongArray(ids.size) { 1 }))
                    states.add(state)
                    tensor(ids).use { input ->
                        state.encoded = profileWork(profile, DirectWorkProfile.Scope.ENCODER_RUN) {
                            graphWork { encoder.session.run(mapOf("input_ids" to input, "attention_mask" to state.mask)) }
                        }
                    }
                }
            }
            open("decoder_model.onnx", 192).use { decoder ->
                for (state in states) {
                    step(decoder.session, state, true)
                    val encoded = state.encoded; state.encoded = null; encoded?.close()
                }
            }
            fun finish(index: Int, state: State) {
                if (state.repetition.rejected) {
                    if (onRejected == null) throw DirectTranslationRejected(DirectRejectionReason.REPETITION)
                    onRejected(index, DirectRejectionReason.REPETITION.wire)
                    return
                }
                if (!state.ended) {
                    if (onRejected == null) throw DirectTranslationRejected(DirectRejectionReason.NO_EOS)
                    onRejected(index, DirectRejectionReason.NO_EOS.wire)
                    return
                }
                val translated = profileWork(profile, DirectWorkProfile.Scope.OUTPUT_DECODE) { codec.decode(state.history) }
                if (!translated.any { it.isLetter() && Character.UnicodeBlock.of(it) == Character.UnicodeBlock.ARABIC }) {
                    if (onRejected == null) throw DirectTranslationRejected(DirectRejectionReason.NO_ARABIC)
                    onRejected(index, DirectRejectionReason.NO_ARABIC.wire)
                    return
                }
                delivered(index, translated, (System.nanoTime() - began) / 1_000_000L)
            }
            if (states.any { !it.complete }) {
                open("decoder_with_past_model.onnx", 192).use { decoder ->
                    val bindings = DirectCacheBindings.compile(decoder.session.inputNames)
                    for (state in states) {
                        while (!state.complete && state.history.size < state.limit) step(decoder.session, state, false, bindings)
                        finish(state.index, state)
                    }
                }
            } else states.forEach { finish(it.index, it) }
        } finally {
            // Every state is independently owned. Close all even when one close fails.
            var failure: Exception? = null
            for (state in states.asReversed()) try { state.close() } catch (e: Exception) { if (failure == null) failure = e }
            failure?.let { throw it }
        }
        checkpoint("group-released", 0)
    }

    override fun close() {
        val buffers = decoderBuffers; decoderBuffers = null
        try { buffers?.close() } finally { codec.close() }
    }
}
