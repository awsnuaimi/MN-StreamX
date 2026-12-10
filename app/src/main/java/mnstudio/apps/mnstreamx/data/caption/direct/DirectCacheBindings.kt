package mnstudio.apps.mnstreamx.data.caption.direct

/** Compile graph names once per cached-decoder session, not once per token.
 * Preserve the original encoder/decoder cache owner and exact ONNX name mapping. */
internal object DirectCacheBindings {
    data class Binding(val input: String, val output: String, val fromFirst: Boolean)

    fun compile(names: Iterable<String>): List<Binding> = names.mapNotNull { name ->
        if (!name.startsWith("past_key_values.")) null
        else Binding(name, name.replaceFirst("past_key_values.", "present."), name.contains(".encoder."))
    }
}
