package io.github.csn8079.gnssbridge.data

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.Result
import com.google.zxing.common.BitMatrix
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * QR encoding that makes sure zxing's own reader finds the code again.
 *
 * For a payload the size of a pairing link, zxing's automatic mask choice ends up on a mask whose
 * data area looks to its detector like further finder patterns. Such a code is not detected at all
 * once it is more than a few pixels per module, which is exactly what the phone shows on screen.
 * The tablet's scanner is zxing as well, so every mask is tried until the result reads back.
 */
object ReadableQr {
    /** Pixels per module for the read-back check; the detection problem shows from about 7 px. */
    private const val CHECK_MODULE_PX = 8
    private const val QUIET_ZONE_MODULES = 2

    /** One pixel per module, quiet zone included; null only when zxing cannot encode [content] at all. */
    fun encode(content: String): BitMatrix? {
        var last: BitMatrix? = null
        for (mask in 0..7) {
            val matrix = encodeWithMask(content, mask) ?: continue
            last = matrix
            if (readsBack(matrix, content)) return matrix
        }
        // Never seen in practice; showing a code zxing itself cannot read still beats showing none.
        return last
    }

    /** Whether zxing's reader, as the tablet's scanner uses it, decodes [matrix] to [content]. */
    fun readsBack(matrix: BitMatrix, content: String): Boolean {
        val side = matrix.width * CHECK_MODULE_PX
        val pixels = IntArray(side * side)
        var index = 0
        for (y in 0 until side) {
            for (x in 0 until side) {
                val black = matrix.get(x / CHECK_MODULE_PX, y / CHECK_MODULE_PX)
                pixels[index++] = if (black) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            }
        }
        val image = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(side, side, pixels)))
        return try {
            val result: Result = MultiFormatReader().decode(image, mapOf(DecodeHintType.TRY_HARDER to true))
            result.text == content
        } catch (_: ReaderException) {
            false
        } catch (_: ArrayIndexOutOfBoundsException) {
            // zxing's detector indexes out of bounds on some matrices it cannot make sense of.
            false
        }
    }

    private fun encodeWithMask(content: String, mask: Int): BitMatrix? = try {
        QRCodeWriter().encode(
            content,
            BarcodeFormat.QR_CODE,
            0,
            0,
            mapOf(
                EncodeHintType.MARGIN to QUIET_ZONE_MODULES,
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
                EncodeHintType.CHARACTER_SET to "UTF-8",
                EncodeHintType.QR_MASK_PATTERN to mask,
            ),
        )
    } catch (_: Exception) {
        null
    }
}
