package mnstudio.apps.mnstreamx.data.caption

import ai.onnxruntime.OrtSession

internal interface CaptionGraphSession : AutoCloseable {
    val session: OrtSession
}