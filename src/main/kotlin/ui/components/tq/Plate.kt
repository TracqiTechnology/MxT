package ui.components.tq

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import ui.theme.TqColors
import ui.theme.TqTheme

/** Plate border/colour variant (design-system.md, "Plate (card)"). */
enum class PlateVariant { Normal, Highlighted, Amber }

/**
 * Plate (card): vertical gradient tq-plate-1 to tq-plate-2, a 1 px 135 degree gradient border,
 * top-left and bottom-right corners chamfered 14 px, no drop shadow. [Highlighted] draws a
 * violet (#A98BFF) border, [Amber] an amber one. With [onClick] the whole plate is a button
 * (`Role.Button`) and its text content is merged into one node.
 */
@Composable
fun Plate(
    modifier: Modifier = Modifier,
    variant: PlateVariant = PlateVariant.Normal,
    onClick: (() -> Unit)? = null,
    contentPadding: PaddingValues = PaddingValues(20.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = TqTheme.colors
    val shape = TqShapes.Plate
    val clickable = if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier
    Column(
        modifier = modifier
            .background(Brush.verticalGradient(listOf(colors.plate1, colors.plate2)), shape)
            .border(1.dp, plateBorderBrush(colors, variant), shape)
            .clip(shape)
            .then(clickable)
            .padding(contentPadding),
        content = content,
    )
}

/** The border gradient: 135 degrees, four stops at 0 / 40 / 60 / 100 %. */
internal fun plateBorderBrush(colors: TqColors, variant: PlateVariant): Brush {
    val base: Color
    val alphas: List<Float>
    when (variant) {
        PlateVariant.Normal -> {
            base = colors.ink
            alphas = if (colors.isDark) listOf(0.20f, 0.06f, 0.04f, 0.13f) else listOf(0.20f, 0.09f, 0.07f, 0.16f)
        }
        PlateVariant.Highlighted -> {
            base = colors.violet
            alphas = listOf(0.75f, 0.25f, 0.20f, 0.50f)
        }
        PlateVariant.Amber -> {
            base = colors.amber
            alphas = listOf(0.90f, 0.30f, 0.25f, 0.70f)
        }
    }
    return Brush.linearGradient(
        0.0f to base.copy(alpha = alphas[0]),
        0.4f to base.copy(alpha = alphas[1]),
        0.6f to base.copy(alpha = alphas[2]),
        1.0f to base.copy(alpha = alphas[3]),
        start = Offset.Zero,
        end = Offset.Infinite,
    )
}

