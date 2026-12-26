package ui.screens.torquetiming

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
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
import domain.math.map.Map3d
import ui.components.ChartSeries
import ui.components.HeatmapChart
import ui.components.LineChart
import ui.components.MapPickerDialog
import ui.components.OriginalAndCalculated
import ui.components.SideBySideTables
import ui.components.TimingCharts
import ui.components.tq.Plate
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqSegmented
import ui.screens.kfmiop.KfmiopNotices
import ui.screens.kfmirl.KfmirlNotices
import ui.screens.kfzw.KfzwNotices
import ui.screens.kfzw.KfzwTargetMaxLoadRow
import ui.screens.kfzw.SwitchMapList
import ui.screens.kfzwop.KfzwopNotices
import ui.theme.TqTheme
import kotlin.math.abs

private enum class BoostDisplayUnit(val label: String) {
    PSI("PSI"),
    MBAR("mbar abs");

    fun convert(psi: Double): Double = when (this) {
        PSI -> psi
        MBAR -> psi / 0.0145038 + 1013.0
    }

    fun convertMap(map: Map3d): Map3d {
        if (this == PSI) return map
        val newZ = Array(map.zAxis.size) { r ->
            Array(map.zAxis[r].size) { c -> convert(map.zAxis[r][c]) }
        }
        return Map3d(map.xAxis, map.yAxis, newZ)
    }

    fun convertPoints(points: List<Pair<Double, Double>>): List<Pair<Double, Double>> =
        if (this == PSI) points else points.map { (rpm, psi) -> rpm to convert(psi) }
}

/**
 * Per-pill Tables / Charts content inside the active map [Plate] of [TorqueTimingScreen].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TorqueTimingMapContent(
    state: TorqueTimingUiState,
    vm: TorqueTimingViewModel,
    onSelectMap: () -> Unit,
    onOpenSetup: () -> Unit,
) {
    val activeLabel = state.pillLabel(state.activePill)
    val isMissing = when (state.activePill) {
        TorqueTimingPill.KFMIOP -> !state.kfmiopState.kfmiopMapConfigured
        TorqueTimingPill.KFMIRL -> state.kfmiopState.kfmirl.pair == null
        TorqueTimingPill.KFZWOP -> !state.kfzwopState.kfzwopMapConfigured
        TorqueTimingPill.KFZWOP2 -> state.kfzwopState.switched == null
        TorqueTimingPill.KFZW -> !state.kfzwState.kfzwMapConfigured && !state.kfzwState.useMultiSwitchMode
        TorqueTimingPill.KFZW2 -> state.kfzwState.switched == null
        TorqueTimingPill.KNOCK, TorqueTimingPill.TORQUE_MONITOR -> false
    }

    Plate(
        modifier = Modifier.fillMaxWidth().testTag("torque-timing-map-plate"),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(18.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // Controls row: Tables / Charts toggle, optional MED17 sub-pickers, and Select Map.
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    TqSegmented(
                        options = TorqueTimingViewMode.entries,
                        selected = state.viewMode,
                        onSelect = vm::selectViewMode,
                        label = { it.label },
                        optionTag = { "torque-timing-mode-${it.name.lowercase()}" },
                    )
                    // MED17 4-mode KFZWOP picker
                    if (state.activePill == TorqueTimingPill.KFZWOP && state.kfzwopState.hasDualInjectionVariants) {
                        val modes = state.kfzwopState.med17Variants.filter { it.second != null }
                        if (modes.size > 1) {
                            TqSegmented(
                                options = modes.map { it.first },
                                selected = state.kfzwopState.activeMed17Mode,
                                onSelect = { mode ->
                                    modes.firstOrNull { it.first == mode }?.second?.let { def ->
                                        vm.kfzwop?.selectMed17Mode(mode, def)
                                    }
                                },
                                label = { it },
                                optionTag = { "kfzwop-variant-${it.lowercase().replace('+', '-')}" },
                            )
                        }
                    }
                    // MED17 DS1 Gasoline/Ethanol + 0..9 switch picker
                    if (state.activePill == TorqueTimingPill.KFZW && state.kfzwState.isDs1MapSwitch && state.kfzwState.useMultiSwitchMode) {
                        val activeName = state.kfzwState.switchMaps.getOrNull(state.kfzwState.activeSwitchIndex)
                            ?.second?.first?.tableName.orEmpty()
                        val activeFuel = if (activeName.contains("Ethanol", ignoreCase = true)) "Ethanol" else "Gasoline"
                        val slotRegex = remember { Regex("""(?:Gasoline|Ethanol)\s+(\d+)""", RegexOption.IGNORE_CASE) }
                        val activeSlot = slotRegex.find(activeName)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0

                        TqSegmented(
                            options = listOf("Gasoline", "Ethanol"),
                            selected = activeFuel,
                            onSelect = { fuel -> vm.kfzw?.selectDs1FuelAndSwitch(fuel, activeSlot) },
                            label = { it },
                            optionTag = { "kfzw-fuel-${it.lowercase()}" },
                        )
                        TqSegmented(
                            options = (0..9).toList(),
                            selected = activeSlot,
                            onSelect = { slot -> vm.kfzw?.selectDs1FuelAndSwitch(activeFuel, slot) },
                            label = { it.toString() },
                            optionTag = { "kfzw-switch-$it" },
                        )
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = state.activeDefinitionName() ?: "No Definition Selected",
                        style = TqTheme.typography.bodySmall,
                        color = TqTheme.colors.text2,
                        modifier = Modifier.testTag("torque-timing-map-name"),
                    )
                    TqOutlineButton(
                        text = "Select Map",
                        onClick = onSelectMap,
                        size = TqButtonSize.MEDIUM,
                        modifier = Modifier.testTag("torque-timing-select-map"),
                    )
                }
            }

            if (state.activePill == TorqueTimingPill.KFZW) {
                KfzwModeRow(state, vm)
            }

            if (isMissing && !state.mapsRead) {
                // A BIN still being read, or unreadable, says nothing about what the definition holds.
                Text("No map loaded", style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text2)
            } else if (isMissing) {
                MissingMapEmptyState(mapLabel = activeLabel, onOpenSetup = onOpenSetup)
            } else {
                when (state.activePill) {
                    TorqueTimingPill.KFMIOP -> {
                        KfmiopNotices(state.kfmiopState, onApplyRpmAxis = vm::applyKfmirlRpmAxisToKfmiop)
                        KfmiopPillContent(state)
                    }
                    TorqueTimingPill.KFMIRL -> {
                        KfmirlNotices(
                            state.kfmiopState.kfmirl,
                            onTargetMaxLoadChange = vm::updateKfmirlTargetMaxLoad,
                            onScaleLoadZValuesChange = vm::setKfmirlScaleLoadZValues,
                        )
                        KfmirlPillContent(state, vm)
                    }
                    TorqueTimingPill.KFZWOP -> KfzwopPillContent(state, vm, switched = false)
                    TorqueTimingPill.KFZWOP2 -> KfzwopPillContent(state, vm, switched = true)
                    TorqueTimingPill.KFZW -> KfzwPillContent(state, vm, switched = false)
                    TorqueTimingPill.KFZW2 -> KfzwPillContent(state, vm, switched = true)
                    TorqueTimingPill.KNOCK, TorqueTimingPill.TORQUE_MONITOR -> Unit
                }
            }
        }
    }
}

@Composable
private fun KfmiopPillContent(state: TorqueTimingUiState) {
    val iop = state.kfmiopState
    if (state.viewMode == TorqueTimingViewMode.TABLES) {
        if (iop.isScalar) {
            SideBySideTables(
                inputLabel = "${state.kfmiopLabel} (Original)",
                inputMap = iop.normalizedKfmiop,
                outputLabel = "${state.kfmiopLabel} (Calculated)",
                outputMap = iop.scalarOutputMap,
                tag = "kfmiop",
                modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
            )
        } else {
            SideBySideTables(
                inputLabel = "${state.kfmiopLabel} (Original)",
                inputMap = iop.normalizedKfmiop,
                outputLabel = "${state.kfmiopLabel} (Calculated)",
                outputMap = iop.finalOutputKfmiop,
                tag = "kfmiop",
                modifier = Modifier.fillMaxWidth().heightIn(min = 360.dp),
            )
        }
    } else {
        // Boost charts live exclusively under KFMIOP -> Charts (Boost / Boost Comparison tabs removed).
        var unit by remember { mutableStateOf(BoostDisplayUnit.PSI) }
        val colors = TqTheme.colors
        val currentPoints = remember(iop.currentPeakBoost, unit) { unit.convertPoints(iop.currentPeakBoost) }
        val targetPoints = remember(iop.targetPeakBoost, unit) { unit.convertPoints(iop.targetPeakBoost) }
        val inputBoost = remember(iop.kfmiopResult?.inputBoost, unit) { iop.kfmiopResult?.inputBoost?.let(unit::convertMap) }
        val outputBoost = remember(iop.finalOutputBoost, unit) { iop.finalOutputBoost?.let(unit::convertMap) }

        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TqSegmented(
                    options = BoostDisplayUnit.entries,
                    selected = unit,
                    onSelect = { unit = it },
                    label = { it.label },
                    optionTag = { "kfmiop-boost-unit-${it.name.lowercase()}" },
                )
            }
            SideBySideTables(
                inputLabel = "Boost (Current) — ${unit.label}",
                inputMap = inputBoost,
                outputLabel = "Boost (Rescaled) — ${unit.label}",
                outputMap = outputBoost ?: iop.kfmiopResult?.outputBoost?.let(unit::convertMap),
                tag = "kfmiop",
                modifier = Modifier.fillMaxWidth().heightIn(min = 360.dp),
            )
            LineChart(
                series = listOfNotNull(
                    currentPoints.takeIf { it.isNotEmpty() }?.let {
                        ChartSeries(name = "Current", points = it, color = colors.text2, strokeWidth = 2f)
                    },
                    targetPoints.takeIf { it.isNotEmpty() }?.let {
                        ChartSeries(name = "Target", points = it, color = colors.amber, strokeWidth = 2.5f)
                    },
                ),
                title = "Peak Boost vs RPM (${unit.label})",
                xAxisLabel = "RPM",
                yAxisLabel = unit.label,
                modifier = Modifier.fillMaxWidth().height(280.dp).testTag("kfmiop-boost-chart"),
            )
            if (inputBoost != null && outputBoost != null) {
                HeatmapChart(
                    originalMap = inputBoost,
                    calculatedMap = outputBoost,
                    title = "Boost Delta (${unit.label})",
                    modifier = Modifier.fillMaxWidth().height(260.dp).testTag("kfmiop-boost-heatmap"),
                )
            }
        }
    }
}

@Composable
private fun KfmirlPillContent(state: TorqueTimingUiState, vm: TorqueTimingViewModel) {
    val kfmirl = state.kfmiopState.kfmirl
    if (state.viewMode == TorqueTimingViewMode.TABLES) {
        val original = kfmirl.pair?.second
        val output = kfmirl.output
        OriginalAndCalculated(
            name = state.kfmirlLabel,
            original = original,
            calculated = output,
            onEdited = { vm.kfmiop?.updateKfmirlLoads(it) },
            onReset = if (kfmirl.edits != null) ({ vm.kfmiop?.resetKfmirlLoads() }) else null,
            tag = "kfmirl",
            ringed = cellChangedPredicate(original, output),
            modifier = Modifier.fillMaxWidth().heightIn(min = 360.dp),
        )
    } else {
        TimingCharts(
            originalMap = kfmirl.pair?.second,
            calculatedMap = kfmirl.output,
            heatmapTitle = "${state.kfmirlLabel} Delta",
            sliceTitle = "${state.kfmirlLabel} Load vs RPM",
            sliceYLabel = "Load (%)",
            contourTitle = "${state.kfmirlLabel} Contours",
            modifier = Modifier.fillMaxWidth().height(420.dp),
        )
    }
}

@Composable
private fun KfzwopPillContent(state: TorqueTimingUiState, vm: TorqueTimingViewModel, switched: Boolean) {
    val op = state.kfzwopState
    val name = if (switched) "KFZWOP2" else state.kfzwopLabel
    val original = if (switched) op.switched?.original else op.originalKfzwop
    val output = if (switched) op.switched?.output else op.outputKfzwop
    val isEdited = if (switched) op.switched?.changed == true else (op.edits != null || op.source != op.originalKfzwop)

    KfzwopNotices(
        state = op,
        mapLabel = name,
        onApplyXAxis = vm::applyKfmiopLoadAxisToKfzwop,
        onApplyYAxis = vm::applyKfmiopRpmAxisToKfzwop,
    )
    if (state.viewMode == TorqueTimingViewMode.TABLES) {
        OriginalAndCalculated(
            name = name,
            original = original,
            calculated = output,
            onEdited = {
                vm.kfzwop?.showSwitched(switched)
                vm.kfzwop?.updateCalculated(it)
            },
            onReset = if (isEdited) ({
                vm.kfzwop?.showSwitched(switched)
                vm.kfzwop?.resetShown()
            }) else null,
            onMapPasted = {
                vm.kfzwop?.showSwitched(switched)
                vm.kfzwop?.pasteMap(it)
            },
            tag = if (switched) "kfzwop2" else "kfzwop",
            ringed = cellChangedPredicate(original, output),
            modifier = Modifier.fillMaxWidth().heightIn(min = 360.dp),
        )
    } else {
        TimingCharts(
            originalMap = original,
            calculatedMap = output,
            modifier = Modifier.fillMaxWidth().height(420.dp),
        )
    }
}

@Composable
private fun KfzwPillContent(state: TorqueTimingUiState, vm: TorqueTimingViewModel, switched: Boolean) {
    val zw = state.kfzwState
    val useMulti = !switched && zw.useMultiSwitchMode
    val name = when {
        switched -> "KFZW2"
        useMulti -> {
            val rawName = zw.switchMaps.getOrNull(zw.activeSwitchIndex)?.second?.first?.tableName.orEmpty()
            val match = Regex("""(Gasoline|Ethanol)\s+(\d+)""", RegexOption.IGNORE_CASE).find(rawName)
            if (match != null) "KFZW ${match.groupValues[1]} ${match.groupValues[2]}" else "KFZW"
        }
        else -> "KFZW"
    }
    val original = when {
        switched -> zw.switched?.original
        useMulti -> zw.activeSwitchOriginal
        else -> zw.originalKfzw
    }
    val output = when {
        switched -> zw.switched?.output
        useMulti -> zw.activeSwitchOutput
        else -> zw.outputKfzw
    }
    val isEdited = when {
        switched -> zw.switched?.changed == true
        useMulti -> zw.activeSwitchIsEdited
        else -> zw.edits != null || zw.source != zw.originalKfzw
    }

    KfzwNotices(
        state = zw,
        switched = switched,
        onApplyXAxis = vm::applyKfmiopLoadAxisToKfzw,
        onApplyYAxis = vm::applyKfmiopRpmAxisToKfzw,
    )
    if (state.viewMode == TorqueTimingViewMode.TABLES) {
        OriginalAndCalculated(
            name = name,
            original = original,
            calculated = output,
            onEdited = {
                if (useMulti) {
                    vm.kfzw?.updateSwitchCalculated(it)
                } else {
                    vm.kfzw?.showSwitched(switched)
                    vm.kfzw?.updateSingleCalculated(it)
                }
            },
            onReset = if (isEdited) ({
                if (useMulti) {
                    vm.kfzw?.resetSwitch()
                } else {
                    vm.kfzw?.showSwitched(switched)
                    vm.kfzw?.resetSingle()
                }
            }) else null,
            onMapPasted = {
                if (useMulti) {
                    vm.kfzw?.pasteSwitchMap(it)
                } else {
                    vm.kfzw?.showSwitched(switched)
                    vm.kfzw?.pasteSingleMap(it)
                }
            },
            tag = if (switched) "kfzw2" else "kfzw",
            ringed = cellChangedPredicate(original, output),
            modifier = Modifier.fillMaxWidth().heightIn(min = 360.dp),
        )
    } else {
        TimingCharts(
            originalMap = original,
            calculatedMap = output,
            modifier = Modifier.fillMaxWidth().height(420.dp),
        )
    }
}

/** KFZW's single map or switch maps, which switch map, and the max load it is stretched to beside a single-value KFMIOP. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KfzwModeRow(state: TorqueTimingUiState, vm: TorqueTimingViewModel) {
    val zw = state.kfzwState
    var showPicker by remember { mutableStateOf(false) }
    if (showPicker) {
        MapPickerDialog(
            title = "Add Switch Map",
            tableDefinitions = zw.tableDefinitions,
            initialValue = null,
            onSelected = vm::addKfzwSwitchMap,
            onDismiss = { showPicker = false },
        )
    }
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        if (zw.canToggleMultiSwitch) {
            if (zw.useMultiSwitchMode) {
                TqOutlineButton(
                    text = "Single Map Mode",
                    onClick = { vm.setKfzwMultiSwitch(false) },
                    size = TqButtonSize.SMALL,
                    modifier = Modifier.testTag("kfzw-mode-single-map"),
                )
            } else {
                TqOutlineButton(
                    text = "Multi-Switch (${zw.switchMapTotalCount})",
                    onClick = { vm.setKfzwMultiSwitch(true) },
                    size = TqButtonSize.SMALL,
                    modifier = Modifier.testTag("kfzw-mode-multi-switch"),
                )
            }
        }
        KfzwTargetMaxLoadRow(zw, onSingleChange = vm::updateKfzwTargetMaxLoad, onSwitchChange = vm::updateKfzwSwitchTargetMaxLoad)
        if (zw.useMultiSwitchMode) {
            SwitchMapList(
                state = zw,
                onSelect = vm::setActiveKfzwSwitch,
                onAdd = { showPicker = true },
                onRemove = vm::removeKfzwSwitchMap,
                onDiscoverAll = vm::discoverAllKfzwSwitchMaps,
            )
        }
    }
}

private fun cellChangedPredicate(original: Map3d?, calculated: Map3d?): ((Int, Int) -> Boolean)? {
    if (original == null || calculated == null) return null
    return { r, c ->
        val orig = original.zAxis.getOrNull(r)?.getOrNull(c)
        val calc = calculated.zAxis.getOrNull(r)?.getOrNull(c)
        orig != null && calc != null && abs(calc - orig) > 1e-4
    }
}

/** The definition behind the map on screen, or null when none is picked. */
private fun TorqueTimingUiState.activeDefinitionName(): String? = when (activePill) {
    TorqueTimingPill.KFMIOP -> kfmiopState.kfmiopPair?.first?.tableName
    TorqueTimingPill.KFMIRL -> kfmiopState.kfmirl.pair?.first?.tableName
    TorqueTimingPill.KFZWOP -> kfzwopState.kfzwopPair?.first?.tableName
    TorqueTimingPill.KFZWOP2 -> kfzwopState.switched?.definition?.tableName
    TorqueTimingPill.KFZW ->
        if (kfzwState.useMultiSwitchMode) kfzwState.switchMaps.getOrNull(kfzwState.activeSwitchIndex)?.second?.first?.tableName
        else kfzwState.kfzwPair?.first?.tableName
    TorqueTimingPill.KFZW2 -> kfzwState.switched?.definition?.tableName
    TorqueTimingPill.KNOCK, TorqueTimingPill.TORQUE_MONITOR -> null
}

@Composable
internal fun MissingMapEmptyState(
    mapLabel: String,
    onOpenSetup: () -> Unit,
) {
    val colors = TqTheme.colors
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 220.dp)
            .padding(24.dp)
            .testTag("torque-timing-missing-map"),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "$mapLabel is not in this definition",
                style = TqTheme.typography.titleMedium,
                color = colors.text,
            )
            TqOutlineButton(
                text = "Open Setup",
                onClick = onOpenSetup,
                size = TqButtonSize.MEDIUM,
                modifier = Modifier.testTag("torque-timing-open-setup"),
            )
        }
    }
}
