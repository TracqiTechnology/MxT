package ui.screens.kfzw

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPillField
import ui.theme.TqTheme
import java.util.Locale

/** The max load KFZW's load axis is stretched to, where KFMIOP is a single value. */
@Composable
internal fun KfzwTargetMaxLoadRow(state: KfzwUiState, onSingleChange: (String) -> Unit, onSwitchChange: (String) -> Unit) {
    val multi = state.useMultiSwitchMode
    // Switch maps take a target of their own beside any KFMIOP; the single map only beside a single-value one.
    if (!multi && !state.kfmiopIsScalar) return
    val colors = TqTheme.colors
    Row(
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "KFZW target max load (file: ${"%.2f".format(Locale.ROOT, if (multi) state.switchKfmiopScalarValue else state.singleKfmiopScalarValue)} %)",
            style = TqTheme.typography.bodySmall,
            color = colors.text2,
        )
        TqPillField(
            value = if (multi) state.switchTargetMaxLoad else state.singleTargetMaxLoad,
            onValueChange = if (multi) onSwitchChange else onSingleChange,
            modifier = Modifier.width(130.dp).testTag(if (multi) "kfzw-switch-target-max-load" else "kfzw-target-max-load"),
        )
        Text("%", style = TqTheme.typography.bodySmall, color = colors.text3)
    }
}

/** Which switch maps the page works on: the one shown, and the ones to add, take away or find in the definition. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SwitchMapList(
    state: KfzwUiState,
    onSelect: (Int) -> Unit,
    onAdd: () -> Unit,
    onRemove: (Int) -> Unit,
    onDiscoverAll: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val colors = TqTheme.colors
    val active = state.switchMaps.getOrNull(state.activeSwitchIndex)
    fun name(index: Int, map: String?) = "Map $index: ${map ?: "Not found in XDF"}"
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            TqOutlineButton(
                text = active?.let { (index, pair) -> name(index, pair?.first?.tableName) } ?: "No switch map",
                onClick = { expanded = true },
                size = TqButtonSize.SMALL,
                modifier = Modifier.testTag("kfzw-switch-active-map"),
            )
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                state.switchMaps.forEachIndexed { listIndex, (index, pair) ->
                    DropdownMenuItem(
                        text = { Text(name(index, pair?.first?.tableName), style = TqTheme.typography.bodySmall) },
                        onClick = {
                            onSelect(listIndex)
                            expanded = false
                        },
                    )
                }
            }
        }
        active?.let { (index, _) ->
            TqOutlineButton(
                text = "Remove",
                onClick = { onRemove(index) },
                size = TqButtonSize.SMALL,
                modifier = Modifier.testTag("kfzw-switch-remove"),
            )
        }
        TqOutlineButton(text = "+ Add Switch Map", onClick = onAdd, size = TqButtonSize.SMALL)
        val resolved = state.switchMaps.count { it.second != null }
        val discovered = state.discoveredDs1Maps.size
        if (discovered > resolved) {
            TqOutlineButton(
                text = "Load All DS1 Switch Maps ($discovered)",
                onClick = onDiscoverAll,
                size = TqButtonSize.SMALL,
                modifier = Modifier.testTag("kfzw-switch-discover-all"),
            )
        }
        if (discovered > 0) {
            Text(
                text = "$resolved of $discovered DS1 switch maps active",
                style = TqTheme.typography.bodySmall,
                color = colors.text2,
                modifier = Modifier.testTag("kfzw-switch-coverage-note"),
            )
        }
    }
}

/**
 * Banner shown when KFMIOP emitted an axis edit. When the breakpoint counts
 * match the consumer's native axis, Apply copies it directly (ME7 shared
 * storage keeps working). When they differ, Apply is offered only where the
 * caller can stretch the native axis instead ([stretchWhenSizesDiffer]: the
 * load axis off MED17, unchanged from before bug #15); otherwise the KFMIOP
 * axis is shown as a read-only reference (MED17 load axis, and any RPM
 * mismatch, which the writer always refused). A non-null [refusal] means the
 * synced axis cannot be trusted: the banner gives that reason and no Apply.
 */
@Composable
internal fun AxisSyncBanner(
    label: String,
    mapLabel: String,
    syncAxis: Array<Double>?,
    editedAxis: Array<Array<Double>>,
    onApply: (Array<Double>) -> Unit,
    testTagPrefix: String,
    stretchWhenSizesDiffer: Boolean = false,
    refusal: String? = null
) {
    if (syncAxis == null || syncAxis.isEmpty() ||
        editedAxis.isEmpty() || editedAxis[0].isEmpty() ||
        syncAxis.contentEquals(editedAxis[0])
    ) return

    val colors = TqTheme.colors
    val applicable = refusal == null && (stretchWhenSizesDiffer || syncAxis.size == editedAxis[0].size)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text = label, style = TqTheme.typography.bodySmall, color = colors.text2)
            if (applicable) {
                TqOutlineButton(
                    text = "Apply to $mapLabel",
                    onClick = { onApply(syncAxis) },
                    size = TqButtonSize.SMALL,
                    modifier = Modifier.testTag("$testTagPrefix-apply"),
                )
            }
        }
        if (refusal != null) {
            Text(
                text = refusal,
                style = TqTheme.typography.bodySmall,
                color = colors.warn,
                modifier = Modifier.testTag("$testTagPrefix-kp-refused"),
            )
        } else if (!applicable) {
            Text(
                text = "Reference only — KFMIOP has ${syncAxis.size} breakpoints but this " +
                    "ECU's $mapLabel keeps its own ${editedAxis[0].size}-point axis: " +
                    syncAxis.joinToString(", ") { "%.2f".format(Locale.ROOT, it) },
                style = TqTheme.typography.bodySmall,
                color = colors.text2,
                modifier = Modifier.testTag("$testTagPrefix-reference"),
            )
        }
    }
}
