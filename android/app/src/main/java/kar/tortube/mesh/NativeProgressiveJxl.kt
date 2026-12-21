package kar.tortube.mesh

import android.graphics.Bitmap
import android.util.Log
import java.nio.ByteBuffer

data class ProgressiveDecodeResult(
    val bitmap: Bitmap,
    val isFullImage: Boolean,
)

/**
 * JNI bridge to [libtortube_jxl.so] -> [libjxl.so] for TRUE codestream-level
 * progressive JPEG XL encoding (DC 1:8 + progressive AC + QProgressive AC + center-first)
 * and partial-stream progressive decoding via `JxlDecoderFlushImage`.
 */
object NativeProgressiveJxl {
    private const val TAG = "NativeProgressiveJxl"

    val isAvailable: Boolean = runCatching {
        // Ensure libjxl.so from jxl-coder is loaded into the process namespace first
        runCatching { System.loadLibrary("jxl") }
        System.loadLibrary("tortube_jxl")
        nativeIsAvailable()
    }.onFailure {
        Log.w(TAG, "Native progressive JXL bridge unavailable: ${it.message}")
    }.getOrDefault(false)

    fun encodeProgressive(bitmap: Bitmap, quality: Int, effort: Int = 3): ByteArray? {
        if (!isAvailable) return null
        return runCatching { nativeEncodeProgressive(bitmap, quality, effort) }.getOrNull()
    }

    /**
     * Decodes either a full OR partial (truncated prefix) progressive JPEG XL bitstream.
     * Returns null if not enough bytes have arrived yet to complete even the DC pass.
     */
    fun decodeProgressive(bytes: ByteArray): ProgressiveDecodeResult? {
        if (!isAvailable || bytes.size < 16) return null
        val meta = IntArray(3)
        val rgba = runCatching { nativeDecodeProgressive(bytes, meta) }.getOrNull() ?: return null
        val w = meta[0]
        val h = meta[1]
        val isFull = meta[2] == 1
        if (w <= 0 || h <= 0 || rgba.size < w * h * 4) return null
        return runCatching {
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(ByteBuffer.wrap(rgba, 0, w * h * 4))
            ProgressiveDecodeResult(bitmap = bmp, isFullImage = isFull)
        }.getOrNull()
    }

    @JvmStatic
    private external fun nativeIsAvailable(): Boolean

    @JvmStatic
    private external fun nativeEncodeProgressive(bitmap: Bitmap, quality: Int, effort: Int): ByteArray?

    @JvmStatic
    private external fun nativeDecodeProgressive(jxlData: ByteArray, outMeta: IntArray): ByteArray?
}
