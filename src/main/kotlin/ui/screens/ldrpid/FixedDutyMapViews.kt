package ui.screens.ldrpid

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.ldrpid.BoostTwin
import domain.model.simulator.plant.EcuCalibrationSnapshot
import ui.components.OriginalAndCalculated
import ui.components.tq.Plate
import ui.theme.TqTheme

@Composable
internal fun BoostTwinMapView(
    original: Pair<TableDefinition, Map3d>?,
    source: Pair<TableDefinition, Map3d>?,
    title: String,
    tag: String,
    openSetup: (() -> Unit)?
) {
    if (original == null) {
        MapNotInDefinition(title, openSetup)
        return
    }
    val origNormalized = if (EcuCalibrationSnapshot.isRpmOnXAxis(original.second)) {
        Map3d.transpose(original.second)
    } else original.second
    val calculated = remember(original, source) {
        source?.let { (srcDef, srcMap) ->
            val copied = BoostTwin.copyToTwin(srcDef, srcMap, original.first, original.second)
            if (EcuCalibrationSnapshot.isRpmOnXAxis(copied)) Map3d.transpose(copied) else copied
        }
    }
    Plate(Modifier.fillMaxWidth()) {
        OriginalAndCalculated(
            title, origNormalized, calculated,
            onEdited = {},
            onReset = null,
            tag = tag,
            ringed = { row, col ->
                origNormalized.zAxis.getOrNull(row)?.getOrNull(col) != calculated?.zAxis?.getOrNull(row)?.getOrNull(col)
            }
        )
    }
}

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
    val lockedBaseBoost = map == FixedDutyMap.BASE_BOOST && 0 !in state.sweep.runs
    val edited = if (lockedBaseBoost) null else state.sweepEdits[map]
    val calculated = if (lockedBaseBoost) null else (edited ?: remember(state) { state.sweepProducts()[map] })
    val factor = state.fixedDuty?.current?.baseBoostFactor?.second
    if (map == FixedDutyMap.BASE_BOOST && factor?.zAxis?.any { row -> row.any { it != 1.0 } } == true) {
        Text("KLFKTAVV is not 1 in this file.", color = TqTheme.colors.warn, style = TqTheme.typography.bodySmall)
    }
    Plate(Modifier.fillMaxWidth()) {
        OriginalAndCalculated(
            title, original, calculated,
            onEdited = if (lockedBaseBoost) ({}) else ({ vm.editSweepMap(map, it) }),
            onReset = if (edited == null) null else ({ vm.editSweepMap(map, null) }),
            tag = tag,
            onMapPasted = if (lockedBaseBoost) null else { pasted ->
                if (calculated == null || pasted.zAxis.size != calculated.zAxis.size ||
                    pasted.zAxis.indices.any { pasted.zAxis[it].size != calculated.zAxis[it].size }
                ) "The pasted map does not match the calculated table's size."
                else {
                    vm.editSweepMap(map, Map3d(calculated.xAxis, calculated.yAxis, pasted.zAxis))
                    null
                }
            },
            ringed = { row, col ->
                calculated != null &&
                    original.zAxis.getOrNull(row)?.getOrNull(col) != calculated.zAxis.getOrNull(row)?.getOrNull(col)
            }
        )
    }
}
