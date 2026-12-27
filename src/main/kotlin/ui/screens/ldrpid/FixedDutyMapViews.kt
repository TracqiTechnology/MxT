package ui.screens.ldrpid

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import domain.math.map.Map3d
import ui.components.OriginalAndCalculated
import ui.components.tq.Plate
import ui.theme.TqTheme

@Composable
internal fun FixedDutyMapView(
    state: LdrpidUiState,
    vm: LdrpidViewModel,
    map: FixedDutyMap,
    title: String,
    tag: String,
    openSetup: (() -> Unit)?
) {
    val original = map.table(state.fixedDuty?.current)?.second
    if (original == null) {
        MapNotInDefinition(title, openSetup)
        return
    }
    val edited = state.sweepEdits[map]
    val calculated = edited ?: remember(state) { state.sweepProducts()[map] }
    val factor = state.fixedDuty?.current?.baseBoostFactor?.second
    if (map == FixedDutyMap.BASE_BOOST && factor?.zAxis?.any { row -> row.any { it != 1.0 } } == true) {
        Text("KLFKTAVV is not 1 in this file.", color = TqTheme.colors.warn, style = TqTheme.typography.bodySmall)
    }
    Plate(Modifier.fillMaxWidth()) {
        OriginalAndCalculated(
            title, original, calculated,
            onEdited = { vm.editSweepMap(map, it) },
            onReset = if (edited == null) null else ({ vm.editSweepMap(map, null) }),
            tag = tag,
            onMapPasted = { pasted ->
                if (calculated == null || pasted.zAxis.size != calculated.zAxis.size ||
                    pasted.zAxis.indices.any { pasted.zAxis[it].size != calculated.zAxis[it].size }
                ) "The pasted map does not match the calculated table's size."
                else {
                    vm.editSweepMap(map, Map3d(calculated.xAxis, calculated.yAxis, pasted.zAxis))
                    null
                }
            },
            ringed = { row, col ->
                original.zAxis.getOrNull(row)?.getOrNull(col) != calculated?.zAxis?.getOrNull(row)?.getOrNull(col)
            }
        )
    }
}
