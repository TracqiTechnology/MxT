package ui.components

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import data.project.draft.WriteTarget
import ui.components.tq.Kicker
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqButtonSize
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqShapes
import ui.theme.TqTheme

/**
 * Shared height of the upward shadow fade above a pinned [WriteBand] and the matching bottom
 * clearance on the scrolled content in [PageWithWriteBand], so at the end of scroll the last row
 * rests strictly above the shadow.
 */
internal val WriteBandShadowHeight = 18.dp

/**
 * One before -> after calculation readout displayed in a [WriteBand] (for example KRKTE or a
 * dual-fuel E0 / E100 pair on MED17).
 */
data class WriteBandValue(
    val label: String?,
    val before: String? = null,
    val after: String,
    val unit: String,
    val change: String? = null,
    val afterLabel: String? = null,
)

/**
 * Calculator write band (`WriteBand`, `FuelingOutput`): chamfered plate pinned under a calculator
 * showing [title], optional before -> after [values] (or calculated-only when
 * [WriteBandValue.before] is `null`), left-side [controls] that stay mounted and interactive even
 * when writing is blocked, optional right-side [options] (replaced by the refusal [reason] /
 * [WriteTarget.Refused.reason]), write [status], and the primary write button labelled by
 * `target.writeLabel(what)` (`"Write <what> to Rev. <n>"` or `"Write <what>"`).
 *
 * Whenever [reason] is non-blank or [target] is [WriteTarget.Refused], [options] are omitted, the
 * refusal text is shown with an amber status dot, and the write button is disabled even if
 * [enabled] is true, while left-side [controls] remain usable (for example curve-fitting actions).
 * At narrow viewports (e.g. 1100 px) clusters wrap onto separate rows before the primary write
 * button can be cut or ellipsized.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WriteBand(
    title: String,
    what: String,
    target: WriteTarget,
    onWrite: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    values: List<WriteBandValue> = emptyList(),
    reason: String? = null,
    status: BinWriteStatus? = null,
    controls: @Composable RowScope.() -> Unit = {},
    options: @Composable RowScope.() -> Unit = {},
) {
    val colors = TqTheme.colors
    val activeReason = reason?.takeIf { it.isNotBlank() } ?: (target as? WriteTarget.Refused)?.reason
    val canWrite = enabled && activeReason == null && target.isWritable
    val shape = TqShapes.Plate

    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(colors.band1, colors.band2)), shape)
            .border(1.dp, colors.bandEdge, shape)
            .clip(shape)
            .padding(horizontal = 24.dp, vertical = 14.dp),
    ) {
        WriteBandTwoClusterLayout(
            left = {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = title,
                        style = TqTheme.typography.titleMedium,
                        color = colors.text,
                    )
                    values.forEach { value ->
                        WriteBandValueBlock(value)
                    }
                    controls()
                }
            },
            right = {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    if (activeReason != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            StatusDot(StatusKind.Warn, size = 8.dp)
                            Text(
                                text = activeReason,
                                style = TqTheme.typography.bodySmall,
                                color = colors.text2,
                                modifier = Modifier.testTag("write-target-reason"),
                            )
                        }
                    } else {
                        options()
                    }
                    if (status != null && status != BinWriteStatus.Idle) {
                        WriteBandStatusNotice(status)
                    }
                    TqPrimaryButton(
                        text = target.writeLabel(what),
                        onClick = onWrite,
                        enabled = canWrite,
                        size = TqButtonSize.MEDIUM,
                    )
                }
            },
        )
    }
}

@Composable
private fun WriteBandValueBlock(value: WriteBandValue) {
    val colors = TqTheme.colors
    val beforeStyle = TqTheme.typography.monoNumbers.copy(
        fontSize = 18.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.SemiBold,
    )
    val afterStyle = TqTheme.typography.headlineLarge.copy(fontFeatureSettings = "tnum")
    val changeStyle = TqTheme.typography.monoNumbers.copy(fontSize = 12.5.sp, lineHeight = 16.sp)

    Row(
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (value.before != null) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (!value.label.isNullOrBlank()) {
                    Kicker(value.label)
                }
                Text(text = value.before, style = beforeStyle, color = colors.text2, maxLines = 1)
            }
            Text(
                text = "→",
                style = TqTheme.typography.bodyMedium,
                color = colors.text3,
                modifier = Modifier.padding(bottom = 3.dp),
            )
        }
        val afterKicker = if (value.before != null) {
            value.afterLabel?.takeIf { it.isNotBlank() }
        } else {
            value.afterLabel?.takeIf { it.isNotBlank() } ?: value.label?.takeIf { it.isNotBlank() }
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (afterKicker != null) {
                Kicker(afterKicker)
            }
            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(text = value.after, style = afterStyle, color = colors.text, maxLines = 1)
                if (value.unit.isNotEmpty()) {
                    Text(
                        text = value.unit,
                        style = TqTheme.typography.monoNumbers,
                        color = colors.text3,
                        maxLines = 1,
                        modifier = Modifier.padding(bottom = 3.dp),
                    )
                }
            }
        }
        if (!value.change.isNullOrBlank()) {
            Text(
                text = value.change,
                style = changeStyle,
                color = colors.text2,
                maxLines = 1,
                modifier = Modifier.padding(bottom = 4.dp),
            )
        }
    }
}

@Composable
private fun WriteBandStatusNotice(status: BinWriteStatus) {
    val colors = TqTheme.colors
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        when (status) {
            BinWriteStatus.Idle -> Unit
            BinWriteStatus.Success -> {
                StatusDot(StatusKind.Ok, size = 8.dp)
                Text(
                    text = "Written successfully",
                    style = TqTheme.typography.bodySmall,
                    color = colors.text2,
                )
            }
            is BinWriteStatus.Blocked -> {
                StatusDot(StatusKind.Warn, size = 8.dp)
                SelectionContainer {
                    Text(
                        text = status.reason,
                        style = TqTheme.typography.bodySmall,
                        color = colors.warn,
                    )
                }
            }
            is BinWriteStatus.Error -> {
                StatusDot(StatusKind.Bad, size = 8.dp)
                SelectionContainer {
                    Text(
                        text = "Write failed: ${status.reason}",
                        style = TqTheme.typography.bodySmall,
                        color = colors.bad,
                    )
                }
            }
        }
    }
}

@Composable
private fun WriteBandTwoClusterLayout(
    left: @Composable () -> Unit,
    right: @Composable () -> Unit,
) {
    Layout(
        content = {
            Box { left() }
            Box { right() }
        },
    ) { measurables, constraints ->
        val hGap = 24.dp.roundToPx()
        val vGap = 12.dp.roundToPx()
        val childConstraints = constraints.copy(minWidth = 0, minHeight = 0)
        val leftPlaceable = measurables[0].measure(childConstraints)
        val rightPlaceable = measurables[1].measure(childConstraints)

        val singleRow = !constraints.hasBoundedWidth ||
            (leftPlaceable.width + hGap + rightPlaceable.width <= constraints.maxWidth)

        if (singleRow) {
            val width = if (constraints.hasBoundedWidth) {
                constraints.maxWidth
            } else {
                leftPlaceable.width + hGap + rightPlaceable.width
            }
            val height = maxOf(leftPlaceable.height, rightPlaceable.height)
            layout(width, height) {
                leftPlaceable.placeRelative(0, (height - leftPlaceable.height) / 2)
                rightPlaceable.placeRelative(
                    (width - rightPlaceable.width).coerceAtLeast(0),
                    (height - rightPlaceable.height) / 2,
                )
            }
        } else {
            val width = constraints.maxWidth
            val height = leftPlaceable.height + vGap + rightPlaceable.height
            layout(width, height) {
                leftPlaceable.placeRelative(0, 0)
                rightPlaceable.placeRelative(
                    (width - rightPlaceable.width).coerceAtLeast(0),
                    leftPlaceable.height + vGap,
                )
            }
        }
    }
}

/**
 * Calculator page container: places [content] in a vertically scrollable viewport above a pinned
 * [band]. Draws an upward [WriteBandShadowHeight] fade from the top of the band over the scroll
 * area and adds matching bottom padding to the scrolled content so scrolling to the end clears the
 * last row strictly above the shadow regardless of how many lines [band] wraps to.
 */
@Composable
fun PageWithWriteBand(
    band: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = TqTheme.colors
    Column(modifier = modifier.fillMaxSize()) {
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(bottom = WriteBandShadowHeight),
                content = content,
            )
            if (scrollState.maxValue > 0 && scrollState.maxValue < Int.MAX_VALUE) {
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(scrollState),
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                )
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .drawBehind {
                    val shadowPx = WriteBandShadowHeight.toPx()
                    drawRect(
                        brush = Brush.verticalGradient(
                            colors = listOf(Color.Transparent, colors.bandShadow),
                            startY = -shadowPx,
                            endY = 0f,
                        ),
                        topLeft = Offset(0f, -shadowPx),
                        size = Size(size.width, shadowPx),
                    )
                },
        ) {
            band()
        }
    }
}
