package mnstudio.apps.mnstreamx.data.caption.root

import androidx.annotation.Keep
import java.nio.ByteBuffer

/** Only immutable, file-backed pages. Never pass heap/anonymous model buffers. */
@Keep internal class SharedWeightsPaging {
    external fun evict(mapping: ByteBuffer, offset: Long, length: Long): Int
    companion object { init { System.loadLibrary("mnx-whisper") } }
}