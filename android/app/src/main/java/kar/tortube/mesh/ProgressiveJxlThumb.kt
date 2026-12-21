package kar.tortube.mesh

import android.graphics.Bitmap
import android.os.Build
import android.util.Base64
import com.awxkee.jxlcoder.JxlChannelsConfiguration
import com.awxkee.jxlcoder.JxlCoder
import com.awxkee.jxlcoder.JxlCompressionOption
import com.awxkee.jxlcoder.JxlDecodingSpeed
import com.awxkee.jxlcoder.JxlEffort
import java.io.File

/**
 * True Progressive JPEG XL (JXL-only) thumbnail encoder/decoder for the TorTube P2P mesh:
 * - Single progressive VarDCT JPEG XL codestream (DC 1:8 + progressive AC + QProgressive AC +
 *   center-first 256x256 groups) encoded via `libjxl.so` (`NativeProgressiveJxl`).
 * - Partial-stream progressive decoding via `JxlDecoderFlushImage()`: renders DC (~10-15% bytes)
 *   and intermediate AC passes (~35-65% bytes) live as P2P chunks stream in, sharpening to full
 *   720x405 HD at 100%.
 * - Also encodes a compact <= 4.2 KB instant JXL preview for immediate gossip card rendering.
 * - Strictly JPEG XL only (no JPEG or WebP fallback).
 */
object ProgressiveJxlThumb {
    const val HD_MAX_WIDTH = 720
    const val HD_MAX_HEIGHT = 405
    const val PREVIEW_MAX_WIDTH = 256
    const val PREVIEW_MAX_HEIGHT = 144
    const val MAX_PREVIEW_BYTES = 4_200
    const val MAX_HD_BYTES = 220_000

    /**
     * Encodes a crisp full-clarity TRUE PROGRESSIVE JPEG XL thumbnail (up to 720x405)
     * with DC 1:8 + multi-pass AC progression for local storage & P2P streaming.
     * Strictly JPEG XL only.
     */
    fun encodeHighClarityJxl(source: Bitmap): ByteArray? {
        val soft = ensureSoftwareArgb8888(source) ?: return null
        val scaled = scaleDown(soft, HD_MAX_WIDTH, HD_MAX_HEIGHT)
        return try {
            for (q in intArrayOf(84, 74, 62, 50)) {
                val jxl = NativeProgressiveJxl.encodeProgressive(scaled, quality = q, effort = 3)
                    ?: runCatching {
                        JxlCoder.encode(
                            bitmap = scaled,
                            channelsConfiguration = JxlChannelsConfiguration.RGB,
                            compressionOption = JxlCompressionOption.LOSSY,
                            effort = JxlEffort.FALCON,
                            quality = q,
                            decodingSpeed = JxlDecodingSpeed.FAST,
                        )
                    }.getOrNull()
                if (jxl != null && jxl.size in 1..MAX_HD_BYTES && JxlCoder.isJXL(jxl)) {
                    return jxl
                }
            }
            null
        } finally {
            if (scaled !== soft && scaled !== source) runCatching { scaled.recycle() }
            if (soft !== source) runCatching { soft.recycle() }
        }
    }

    /**
     * Encodes a tiny instant-load JPEG XL preview (<= 4.2 KB) embedded in gossip cards.
     * Strictly JPEG XL only.
     */
    fun encodeInstantPreviewBase64(source: Bitmap): String? {
        val soft = ensureSoftwareArgb8888(source) ?: return null
        val scaled = scaleDown(soft, PREVIEW_MAX_WIDTH, PREVIEW_MAX_HEIGHT)
        return try {
            for (q in intArrayOf(55, 42, 30, 20)) {
                val jxl = NativeProgressiveJxl.encodeProgressive(scaled, quality = q, effort = 2)
                    ?: runCatching {
                        JxlCoder.encode(
                            bitmap = scaled,
                            channelsConfiguration = JxlChannelsConfiguration.RGB,
                            compressionOption = JxlCompressionOption.LOSSY,
                            effort = JxlEffort.FALCON,
                            quality = q,
                            decodingSpeed = JxlDecodingSpeed.FASTEST,
                        )
                    }.getOrNull()
                if (jxl != null && jxl.size in 1..MAX_PREVIEW_BYTES && JxlCoder.isJXL(jxl)) {
                    return Base64.encodeToString(jxl, Base64.NO_WRAP)
                }
            }
            null
        } finally {
            if (scaled !== soft && scaled !== source) runCatching { scaled.recycle() }
            if (soft !== source) runCatching { soft.recycle() }
        }
    }

    /** Returns true only for valid JPEG XL bitstream bytes. */
    fun isValidJxl(bytes: ByteArray): Boolean =
        bytes.isNotEmpty() && runCatching { JxlCoder.isJXL(bytes) }.getOrDefault(false)

    /**
     * Decodes a PARTIAL or COMPLETE progressive JPEG XL prefix into the sharpest pass available
     * (DC 1:8 -> intermediate AC pass -> full 720x405 HD). Returns null if not enough bytes
     * have arrived yet to render even the DC pass.
     */
    fun decodeProgressivePrefix(bytes: ByteArray): ProgressiveDecodeResult? {
        if (bytes.size < 16 || !isValidJxl(bytes)) return null
        return NativeProgressiveJxl.decodeProgressive(bytes)
    }

    /** Decodes strictly JPEG XL bytes into a Bitmap. Rejects any non-JXL image bytes. */
    fun decodeBytes(bytes: ByteArray): Bitmap? {
        if (bytes.isEmpty()) return null
        return runCatching {
            if (!JxlCoder.isJXL(bytes)) return null
            NativeProgressiveJxl.decodeProgressive(bytes)?.bitmap ?: JxlCoder.decode(bytes)
        }.getOrNull()
    }

    fun decodeFile(file: File): Bitmap? {
        if (!file.exists() || file.length() <= 0L) return null
        return runCatching { decodeBytes(file.readBytes()) }.getOrNull()
    }

    fun decodeBase64(base64: String): Bitmap? =
        runCatching {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            decodeBytes(bytes)
        }.getOrNull()

    private fun ensureSoftwareArgb8888(bitmap: Bitmap): Bitmap? {
        if (bitmap.isRecycled) return null
        val isHardware = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bitmap.config == Bitmap.Config.HARDWARE
        return if (isHardware || bitmap.config != Bitmap.Config.ARGB_8888) {
            runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
        } else {
            bitmap
        }
    }

    private fun scaleDown(bitmap: Bitmap, maxW: Int, maxH: Int): Bitmap {
        val ratio = minOf(
            maxW.toFloat() / bitmap.width.coerceAtLeast(1),
            maxH.toFloat() / bitmap.height.coerceAtLeast(1),
            1f,
        )
        if (ratio >= 0.999f) return bitmap
        val w = (bitmap.width * ratio).toInt().coerceAtLeast(1)
        val h = (bitmap.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, w, h, true)
    }
}
