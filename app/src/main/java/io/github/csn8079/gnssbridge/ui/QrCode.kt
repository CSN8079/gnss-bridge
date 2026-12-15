package io.github.csn8079.gnssbridge.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import com.google.zxing.common.BitMatrix
import io.github.csn8079.gnssbridge.R
import io.github.csn8079.gnssbridge.data.ReadableQr

/** Renders [content] as a QR code that zxing's scanner (the tablet's) is known to read; falls back to the raw text. */
@Composable
fun QrCode(content: String, size: Dp = 240.dp) {
    val sizePx = with(LocalDensity.current) { size.roundToPx() }
    val bitmap = remember(content, sizePx) { ReadableQr.encode(content)?.let { render(it, sizePx) } }
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = stringResource(R.string.qr_content_description),
            modifier = Modifier.size(size),
        )
    } else {
        Text(content, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
    }
}

/** Whole pixels per module, centred, the way zxing's own writer used to do it for us. */
private fun render(matrix: BitMatrix, sizePx: Int): Bitmap {
    val modules = matrix.width
    val multiple = (sizePx / modules).coerceAtLeast(1)
    val padding = (sizePx - modules * multiple) / 2
    val pixels = IntArray(sizePx * sizePx) { 0xFFFFFFFF.toInt() }
    for (my in 0 until modules) {
        for (mx in 0 until modules) {
            if (!matrix.get(mx, my)) continue
            for (line in 0 until multiple) {
                val from = (padding + my * multiple + line) * sizePx + padding + mx * multiple
                pixels.fill(0xFF000000.toInt(), from, from + multiple)
            }
        }
    }
    return createBitmap(sizePx, sizePx).apply {
        setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
    }
}
