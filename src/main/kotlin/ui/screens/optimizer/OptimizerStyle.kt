package ui.screens.optimizer

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/*
 * The Optimizer screen's whole look comes through this file: plate, chip, kicker, primary button and
 * tab strip, all on MaterialTheme roles. When the design-system components land, each wrapper below
 * becomes a call to its counterpart (plate, chip with a kind, kicker, primary button, tab strip) and
 * nothing else on the screen changes.
 */

/** How a chip or kicker reads: fine, to watch, wrong, informative, or neutral. */
internal enum class OptTone { Ok, Warn, Bad, Info, Neutral }

@Composable
internal fun optToneColor(tone: OptTone): Color = with(MaterialTheme.colorScheme) {
    when (tone) {
        OptTone.Ok -> tertiary
        OptTone.Warn -> primaryContainer
        OptTone.Bad -> error
        OptTone.Info -> primary
        OptTone.Neutral -> outline
    }
}

/** The colour of the series a chart plots from the log, against its dashed or grey reference. */
@Composable
internal fun optSeriesColor(): Color = ui.theme.ChartBlue

/** A corner cut: top-left and bottom-right. */
private class OptChamferShape(private val cut: Dp) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val c = with(density) { cut.toPx() }.coerceAtMost(minOf(size.width, size.height) / 2f)
        return Outline.Generic(Path().apply {
            moveTo(c, 0f)
            lineTo(size.width, 0f)
            lineTo(size.width, size.height - c)
            lineTo(size.width - c, size.height)
            lineTo(0f, size.height)
            lineTo(0f, c)
            close()
        })
    }
}

/**
 * A plate: the surface a part of the screen sits on. [highlighted] marks the selected one; [compact]
 * is the small kind a link card uses; [onClick] makes it a button.
 */
@Composable
internal fun OptPlate(
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    compact: Boolean = false,
    onClick: (() -> Unit)? = null,
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val shape = OptChamferShape(if (compact) 10.dp else 14.dp)
    val fill = when {
        highlighted && compact -> colors.primary.copy(alpha = 0.12f)
        compact -> colors.surfaceContainer
        else -> colors.surfaceContainerLow
    }
    val border = if (highlighted) colors.primary.copy(alpha = if (compact) 1f else 0.75f) else colors.outlineVariant
    val width = if (highlighted && compact) 2.dp else 1.dp
    Column(
        modifier = Modifier
            .then(if (compact) Modifier else Modifier.fillMaxWidth())
            .clip(shape)
            .background(fill)
            .border(BorderStroke(width, border), shape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .then(modifier)
            .padding(if (compact) 12.dp else 16.dp),
        verticalArrangement = verticalArrangement,
        content = content
    )
}

/** A short label with a tone, drawn as a pill. */
@Composable
internal fun OptChip(text: String, tone: OptTone, modifier: Modifier = Modifier, textModifier: Modifier = Modifier) {
    val color = optToneColor(tone)
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(50)
    Text(
        text, style = MaterialTheme.typography.bodySmall, color = color,
        modifier = modifier
            .clip(shape)
            .background(color.copy(alpha = 0.12f))
            .border(BorderStroke(1.dp, color.copy(alpha = 0.5f)), shape)
            .padding(PaddingValues(horizontal = 10.dp, vertical = 4.dp))
            .then(textModifier)
    )
}

/** The small tag on a card: "Fix first", "Then". */
@Composable
internal fun OptKicker(text: String, tone: OptTone, modifier: Modifier = Modifier) {
    Text(
        text, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 11.sp,
        color = optToneColor(tone), modifier = modifier
    )
}

@Composable
internal fun OptPrimaryButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit
) {
    Button(onClick = onClick, modifier = modifier, enabled = enabled, content = content)
}

@Composable
internal fun OptTabStrip(titles: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    PrimaryScrollableTabRow(selectedTabIndex = selected, modifier = modifier.fillMaxWidth()) {
        titles.forEachIndexed { index, title ->
            Tab(selected = selected == index, onClick = { onSelect(index) }, text = { Text(title) })
        }
    }
}
