package ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import ui.components.tq.TqButtonSize
import ui.components.tq.TqPicker
import ui.components.tq.tqFocusRing
import ui.theme.TqTheme

/**
 * Shared map-switch selector for MED17 DS1 calculator pages (`Injectors`, `PFI Share`,
 * `Fuel Trim`, `Torque & Timing`, `Boost`).
 *
 * Emits nothing when [switches] is empty (OEM Bosch / non-switched files). When map switch copies
 * exist, renders a `TqPicker` choosing one switch (`"Map switch n"`, which targets both its
 * gasoline and ethanol slots) beside an `"All"` checkbox labelled [allLabel]. When [all] is true,
 * the single-switch picker is disabled so the multi-switch target is unambiguous.
 */
@Composable
fun MapSwitchPicker(
    switches: List<Int>,
    selected: Int,
    all: Boolean,
    onSelect: (Int) -> Unit,
    onAll: (Boolean) -> Unit,
    allLabel: String,
) {
    if (switches.isEmpty()) return

    val colors = TqTheme.colors
    val effectiveSelected = if (selected in switches) selected else switches.first()

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TqPicker(
            options = switches,
            selected = effectiveSelected,
            onSelect = onSelect,
            label = { "Map switch $it" },
            enabled = !all,
            size = TqButtonSize.MEDIUM,
            modifier = Modifier.testTag("map-switch-picker"),
            optionTag = { "map-switch-option-$it" },
        )

        val interactionSource = remember { MutableInteractionSource() }
        val isHovered by interactionSource.collectIsHoveredAsState()
        val isFocused by interactionSource.collectIsFocusedAsState()
        val rowShape = RoundedCornerShape(8.dp)
        val boxShape = RoundedCornerShape(4.dp)

        Row(
            modifier = Modifier
                .testTag("map-switch-all")
                .heightIn(min = 44.dp)
                .tqFocusRing(focused = isFocused, color = colors.text, cornerRadius = 8.dp)
                .clip(rowShape)
                .pointerHoverIcon(PointerIcon.Hand)
                .toggleable(
                    value = all,
                    interactionSource = interactionSource,
                    indication = null,
                    role = Role.Checkbox,
                    onValueChange = onAll,
                )
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val boxFill = when {
                all -> colors.violet
                isHovered -> colors.controlHover
                else -> colors.quietFill
            }
            val boxBorder = when {
                all -> colors.violet
                isHovered -> colors.controlEdgeHover
                else -> colors.outlineBorder
            }
            Box(
                modifier = Modifier
                    .size(16.dp)
                    .clip(boxShape)
                    .background(boxFill, boxShape)
                    .border(1.dp, boxBorder, boxShape),
                contentAlignment = Alignment.Center,
            ) {
                if (all) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        modifier = Modifier.size(12.dp),
                        tint = colors.onAccent,
                    )
                }
            }
            Text(
                text = allLabel,
                style = TqTheme.typography.labelMedium,
                color = if (all || isHovered) colors.text else colors.text2,
                maxLines = 1,
            )
        }
    }
}

/**
 * Picks the initial map switch from [switches], preferring [loggedSwitch] when it is present in
 * the loaded definition and falling back to the first available switch (or `0` when empty).
 */
fun resolveDefaultMapSwitch(switches: List<Int>, loggedSwitch: Int?): Int =
    loggedSwitch?.takeIf { it in switches } ?: switches.firstOrNull() ?: 0
