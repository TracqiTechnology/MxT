package ui.components.tq

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * The TracQi chamfer (design-system.md, "Plate (card)"): the top-left and bottom-right corners
 * are cut by [cut], the other two stay square. CSS equivalent:
 * `clip-path: polygon(c 0, 100% 0, 100% calc(100% - c), calc(100% - c) 100%, 0 100%, 0 c)`.
 *
 * It is a `CornerBasedShape` (top-start and bottom-end carry the cut) so it can also sit in
 * Material's `Shapes`; the layout direction is not mirrored.
 */
class ChamferShape private constructor(
    topStart: CornerSize,
    topEnd: CornerSize,
    bottomEnd: CornerSize,
    bottomStart: CornerSize,
    /** The cut of the top-left and bottom-right corners. */
    val cut: Dp,
) : CornerBasedShape(topStart, topEnd, bottomEnd, bottomStart) {

    constructor(cut: Dp) : this(CornerSize(cut), ZeroCorner, CornerSize(cut), ZeroCorner, cut)

    /** The polygon's vertices in drawing order for a box of [size]; the cut never exceeds half the shorter side. */
    fun vertices(size: Size, density: Density): List<Offset> =
        with(density) { cut.toPx() }.coerceAtMost(minOf(size.width, size.height) / 2f).let { polygon(size, it, it) }

    override fun copy(
        topStart: CornerSize,
        topEnd: CornerSize,
        bottomEnd: CornerSize,
        bottomStart: CornerSize,
    ): CornerBasedShape = ChamferShape(topStart, topEnd, bottomEnd, bottomStart, cut)

    override fun createOutline(
        size: Size,
        topStart: Float,
        topEnd: Float,
        bottomEnd: Float,
        bottomStart: Float,
        layoutDirection: LayoutDirection,
    ): Outline {
        if (topStart + bottomEnd == 0f) return Outline.Rectangle(Rect(Offset.Zero, size))
        val points = polygon(size, topStart, bottomEnd)
        val path = Path().apply {
            moveTo(points[0].x, points[0].y)
            for (i in 1 until points.size) lineTo(points[i].x, points[i].y)
            close()
        }
        return Outline.Generic(path)
    }

    private fun polygon(size: Size, topLeftCut: Float, bottomRightCut: Float): List<Offset> {
        val tl = topLeftCut
        val br = bottomRightCut
        return listOf(
            Offset(tl, 0f),
            Offset(size.width, 0f),
            Offset(size.width, size.height - br),
            Offset(size.width - br, size.height),
            Offset(0f, size.height),
            Offset(0f, tl),
        )
    }

    override fun equals(other: Any?): Boolean = other is ChamferShape && other.cut == cut

    override fun hashCode(): Int = cut.hashCode()

    override fun toString(): String = "ChamferShape(cut=$cut)"
}

private val ZeroCorner = CornerSize(0.dp)

/** Shapes named by the design system. */
object TqShapes {
    /** Plate (card) chamfer: 14 px. */
    val Plate: ChamferShape = ChamferShape(14.dp)

    /** Chip / tag chamfer: 5 px. */
    val Chip: ChamferShape = ChamferShape(5.dp)

    /** Small tag chamfer: 4 px. */
    val ChipSmall: ChamferShape = ChamferShape(4.dp)

    /** Buttons, inputs, search, segmented and nav indicator: radius 999. */
    val Pill: Shape = RoundedCornerShape(percent = 50)
}
