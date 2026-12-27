package ui.components.tq

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import ui.theme.TqTheme

/** Optional step/view status dot: [NONE] omits the dot, [READY] draws 6 dp amber, [DONE] draws 6 dp lime. */
enum class TqStepStatus { NONE, READY, DONE }

internal val LocalViewStepStatus = compositionLocalOf<(String) -> TqStepStatus> { { TqStepStatus.NONE } }

internal fun Modifier.stepStatusSemantics(status: TqStepStatus): Modifier = when (status) {
    TqStepStatus.NONE -> this
    TqStepStatus.READY -> semantics { stateDescription = "Ready to write" }
    TqStepStatus.DONE -> semantics { stateDescription = "Written" }
}

@Composable
fun StepStatusDot(status: TqStepStatus, modifier: Modifier = Modifier) {
    when (status) {
        TqStepStatus.NONE -> Unit
        TqStepStatus.READY -> StatusDot(StatusKind.Warn, modifier = modifier, size = 6.dp)
        TqStepStatus.DONE -> StatusDot(StatusKind.Ok, modifier = modifier, size = 6.dp)
    }
}

private const val PillDisabledAlpha = 0.45f

/**
 * Wrapping view-switcher pills (`ChromeCalibration`, `TorqueTiming`): 36 dp pills inside 44 dp touch
 * targets (`Role.Tab` inside `selectableGroup()`). Active pill uses violet 16 % fill and `text` label;
 * inactive uses `text2` lifting to `text` on hover. Pass [dividerBefore] to draw a 1 dp × 18 dp vertical
 * divider between view groups, [status] for an optional 6 dp decorative status dot, and [trailing] for
 * an optional badge (e.g. BETA tag).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun <T> TqViewPills(
    views: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    label: (T) -> String = { it.toString() },
    dividerBefore: ((T) -> Boolean)? = null,
    status: ((T) -> TqStepStatus)? = null,
    trailing: (@Composable (T) -> Unit)? = null,
    enabled: (T) -> Boolean = { true },
    optionTag: ((T) -> String)? = null,
) {
    val colors = TqTheme.colors
    val statusForLabel = LocalViewStepStatus.current
    FlowRow(
        modifier = modifier.selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        views.forEachIndexed { index, view ->
            if (index > 0 && dividerBefore?.invoke(view) == true) {
                Box(
                    modifier = Modifier
                        .padding(horizontal = 6.dp)
                        .width(1.dp)
                        .height(18.dp)
                        .background(colors.outlineBorder),
                )
            }
            key(view) {
                val viewLabel = label(view)
                val viewStatus = status?.invoke(view) ?: statusForLabel(viewLabel)
                val isSelected = view == selected
                val isEnabled = enabled(view)
                val interactionSource = remember { MutableInteractionSource() }
                val isHovered by interactionSource.collectIsHoveredAsState()
                val isPressed by interactionSource.collectIsPressedAsState()
                val isFocused by interactionSource.collectIsFocusedAsState()

                val fill = when {
                    isSelected -> colors.violet.copy(alpha = 0.16f)
                    !isEnabled -> Color.Transparent
                    isPressed -> colors.controlPressed
                    isHovered -> colors.controlHover
                    else -> Color.Transparent
                }
                val textColor = when {
                    !isEnabled -> colors.text3.copy(alpha = PillDisabledAlpha)
                    isSelected || isHovered || isPressed -> colors.text
                    else -> colors.text2
                }

                Row(
                    modifier = (if (optionTag != null) Modifier.testTag(optionTag(view)) else Modifier)
                        .stepStatusSemantics(viewStatus)
                        .height(44.dp)
                        .then(if (isEnabled) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
                        .selectable(
                            selected = isSelected,
                            interactionSource = interactionSource,
                            indication = null,
                            enabled = isEnabled,
                            role = Role.Tab,
                            onClick = { onSelect(view) },
                        )
                        .padding(vertical = 4.dp)
                        .tqFocusRing(focused = isFocused && isEnabled, color = colors.text)
                        .clip(TqShapes.Pill)
                        .background(fill, TqShapes.Pill)
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = viewLabel,
                        style = TqTheme.typography.labelMedium,
                        color = textColor,
                        maxLines = 1,
                    )
                    trailing?.invoke(view)
                    StepStatusDot(viewStatus)
                }
            }
        }
    }
}
