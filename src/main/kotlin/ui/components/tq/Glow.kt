package ui.components.tq

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.Dp
import org.jetbrains.skia.FilterBlurMode
import org.jetbrains.skia.MaskFilter
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect

/**
 * A soft glow around the component's pill outline: CSS `box-shadow: 0 0 [blur] color`.
 * Skia blur sigma is half the CSS blur radius.
 */
internal fun Modifier.pillGlow(color: Color, blur: Dp): Modifier = drawBehind {
    val sigma = blur.toPx() / 2f
    drawIntoCanvas { canvas ->
        val paint = Paint().apply {
            this.color = org.jetbrains.skia.Color.makeARGB(
                (color.alpha * 255).toInt(), (color.red * 255).toInt(), (color.green * 255).toInt(), (color.blue * 255).toInt(),
            )
            maskFilter = MaskFilter.makeBlur(FilterBlurMode.NORMAL, sigma)
        }
        val radius = CornerRadius(size.height / 2f, size.height / 2f)
        canvas.nativeCanvas.drawRRect(
            org.jetbrains.skia.RRect.makeLTRB(0f, 0f, size.width, size.height, radius.x, radius.y),
            paint,
        )
        paint.close()
    }
}
