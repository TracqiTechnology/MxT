package ui.components.tq

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private val FocusRingWidth = 2.dp
private val FocusRingOffset = 2.dp

/**
 * Unclipped 2 dp focus ring sitting 2 dp outside the component bounds (`outline: 2px solid; outline-offset: 2px`).
 * Place before `.clip(...)` so the outer stroke is not clipped. When [cornerRadius] is null the ring follows a pill.
 */
internal fun Modifier.tqFocusRing(
    focused: Boolean,
    color: Color,
    cornerRadius: Dp? = null,
): Modifier = drawBehind {
    if (!focused) return@drawBehind
    val strokePx = FocusRingWidth.toPx()
    val centerOutset = FocusRingOffset.toPx() + strokePx / 2f
    val radius = cornerRadius?.let { it.toPx() + centerOutset } ?: (size.height / 2f + centerOutset)
    drawRoundRect(
        color = color,
        topLeft = Offset(-centerOutset, -centerOutset),
        size = Size(size.width + centerOutset * 2f, size.height + centerOutset * 2f),
        cornerRadius = CornerRadius(radius, radius),
        style = Stroke(width = strokePx),
    )
}
