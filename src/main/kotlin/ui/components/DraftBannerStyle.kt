package ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPrimaryButton
import ui.theme.TqTheme

internal val DraftPickerOptionPadding = 8.dp

/**
 * Styling primitives for the flat neutral top draft bar (`ChromeDraftBar`).
 *
 * The bar sits at the very top of every open-car section, so its actions use [TqButtonSize.SMALL]
 * (`28.dp`) inside a compact `32.dp` min-height strip with a `1.dp` bottom hairline.
 */
@Composable
internal fun DraftTopBarSurface(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val tq = TqTheme.colors
    val lineColor = tq.line
    Box(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 32.dp)
            .background(tq.nav.copy(alpha = 0.92f))
            .drawBehind {
                val stroke = 1.dp.toPx()
                val y = size.height - stroke / 2f
                drawLine(lineColor, Offset(0f, y), Offset(size.width, y), strokeWidth = stroke)
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        CompositionLocalProvider(
            LocalMinimumInteractiveComponentSize provides Dp.Unspecified,
            LocalContentColor provides tq.text,
            content = content,
        )
    }
}

@Composable
internal fun DraftHairlineDivider(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .width(1.dp)
            .height(16.dp)
            .background(TqTheme.colors.line),
    )
}

/** The bar's primary action (Create draft / Continue / Finish once written). */
@Composable
internal fun DraftPrimaryAction(
    text: String,
    tag: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    TqPrimaryButton(
        text = text,
        onClick = onClick,
        enabled = enabled,
        size = TqButtonSize.SMALL,
        modifier = Modifier.testTag(tag),
    )
}

/** The bar's secondary action (Export…, Mark flashed, untouched Finish, Discard draft…). */
@Composable
internal fun DraftSecondaryAction(
    text: String,
    tag: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    TqOutlineButton(
        text = text,
        onClick = onClick,
        enabled = enabled,
        size = TqButtonSize.SMALL,
        modifier = Modifier.testTag(tag),
    )
}
