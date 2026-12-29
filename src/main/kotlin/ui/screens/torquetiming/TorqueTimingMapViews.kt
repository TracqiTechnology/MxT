package ui.screens.torquetiming

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
import domain.math.CellEdits
import ui.components.MapCellCommit
import ui.components.MapPickerDialog
import ui.components.MapTable
import ui.components.tq.StatusKind
import ui.components.TypedCellActions
import ui.components.tq.Plate
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqSegmented
import ui.screens.kfmiop.KfmiopNotices
import ui.screens.kfmirl.KfmirlNotices
import ui.screens.kfzw.KfzwNotices
import ui.screens.kfzw.KfzwTargetMaxLoadRow
import ui.screens.kfzw.PageNotice
import ui.screens.kfzw.SwitchMapList
import ui.screens.kfzwop.KfzwopNotices
import ui.theme.MxtDimens
import ui.theme.TqTheme
import kotlin.math.abs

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
        TorqueTimingPill.KFZW -> !state.kfzwState.kfzwMapConfigured &&
            (!state.kfzwState.useMultiSwitchMode || state.kfzwState.switchMaps.none { it.second != null })
        TorqueTimingPill.KFZW2 -> state.kfzwState.switched == null
        TorqueTimingPill.KNOCK, TorqueTimingPill.TORQUE_MONITOR -> false
    }

    Plate(
        modifier = Modifier.fillMaxWidth().testTag("torque-timing-map-plate"),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(MxtDimens.space4),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(MxtDimens.space3)) {
            // Optional MED17 sub-pickers and the map definition.
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(MxtDimens.space2),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(MxtDimens.space3),
                    verticalArrangement = Arrangement.spacedBy(MxtDimens.space2),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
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
                    horizontalArrangement = Arrangement.spacedBy(MxtDimens.space3),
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
                        KfmiopPillContent(state, vm)
                    }
                    TorqueTimingPill.KFMIRL -> {
                        if (state.med17 == null) {
                            KfmirlNotices(
                                state.kfmiopState.kfmirl,
                                onTargetMaxLoadChange = vm::updateKfmirlTargetMaxLoad,
                                onScaleLoadZValuesChange = vm::setKfmirlScaleLoadZValues,
                            )
                        }
                        KfmirlPillContent(state, vm)
                    }
                    TorqueTimingPill.KFZWOP -> KfzwopPillContent(state, vm, switched = false)
                    TorqueTimingPill.KFZWOP2 -> KfzwopPillContent(state, vm, switched = true)
                    TorqueTimingPill.KFZW -> KfzwPillContent(state, vm, switched = false)
                    TorqueTimingPill.KFZW2 -> KfzwPillContent(state, vm, switched = true)
                    TorqueTimingPill.KNOCK, TorqueTimingPill.TORQUE_MONITOR -> Unit
                }
            }
            if (state.activePill == TorqueTimingPill.KFMIOP) TorqueMonitorTables(state, vm)
        }
    }
}

@Composable
private fun KfmiopPillContent(state: TorqueTimingUiState, vm: TorqueTimingViewModel) {
    val iop = state.kfmiopState
    if (iop.isScalar) {
        val scalar = iop.scalarOutputMap?.zAxis?.firstOrNull()?.firstOrNull()
        if (scalar != null) {
            val map = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(scalar)))
            TorqueMapTable(
                name = "Max Load", map = map, original = null, tag = "kfmiop", prefix = "kfmiop-output",
                onEdited = if (state.med17 == null) ({ vm.updateEditedScalarValue(it.zAxis[0][0].toString()) }) else null,
            )
        }
    } else {
        val output = iop.writableKfmiop
        TorqueMapTable(
            name = "${state.kfmiopLabel} · % torque",
            map = output ?: iop.normalizedKfmiop,
            original = iop.normalizedKfmiop,
            tag = "kfmiop",
            prefix = "kfmiop-output",
            edits = iop.kfmiopEdits,
            dashed = if (state.med17 != null) pastFileAxis(iop.normalizedKfmiop, output) else null,
            onCommitted = if (output == null) null else ({ vm.kfmiop?.commitKfmiopCells(it) }),
            onReset = if (iop.kfmiopEdits != null) ({ vm.kfmiop?.resetKfmiopCells() }) else null,
        )
    }
}

@Composable
private fun TorqueMonitorTables(state: TorqueTimingUiState, vm: TorqueTimingViewModel) {
    listOfNotNull(state.kfmiUmPreview, state.kfmizuofPreview).forEach { monitor ->
        val tag = "torque-monitor-${monitor.map.name.lowercase()}"
        val edits = state.monitorEdits[monitor.map]
        TorqueMapTable(
            name = monitor.map.name,
            map = monitor.proposed,
            original = monitor.current,
            tag = tag,
            edits = edits,
            onEdited = { vm.editMonitorCells(monitor.map, it) },
            onReset = edits?.let { { vm.editMonitorCells(monitor.map, null) } },
        )
    }
}

@Composable
private fun KfmirlPillContent(state: TorqueTimingUiState, vm: TorqueTimingViewModel) {
    val irl = state.kfmiopState.kfmirl
    TorqueMapTable(
        name = "${state.kfmirlLabel} · % load",
        original = irl.original,
        map = irl.output ?: irl.original,
        tag = "kfmirl",
        edits = irl.edits,
        dashed = if (state.med17 != null) pastFileAxis(irl.original, irl.output, loadInCells = true) else null,
        onCommitted = if (irl.output == null) null else ({ vm.kfmiop?.commitKfmirlCells(it) }),
        onReset = if (irl.edits != null) ({ vm.kfmiop?.resetKfmirlLoads() }) else null,
    )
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
    TorqueMapTable(
        name = "$name · ° crank",
        original = original,
        map = output,
        edits = if (switched) op.switched?.edits else op.edits,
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
    )
}

@Composable
private fun KfzwPillContent(state: TorqueTimingUiState, vm: TorqueTimingViewModel, switched: Boolean) {
    val zw = state.kfzwState
    val useMulti = !switched && zw.useMultiSwitchMode
    val switchDefinition = zw.switchMaps.getOrNull(zw.activeSwitchIndex)?.second?.first
    val name = when {
        switched -> "KFZW2"
        useMulti -> {
            val match = Regex("""(Gasoline|Ethanol)\s+(\d+)""", RegexOption.IGNORE_CASE).find(switchDefinition?.tableName.orEmpty())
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
    val edits = when {
        switched -> zw.switched?.edits
        useMulti -> vm.activeKfzwSwitchEdits(zw, switchDefinition)
        else -> zw.edits
    }

    if (state.med17 == null) {
        KfzwNotices(
            state = zw,
            switched = switched,
            onApplyXAxis = vm::applyKfmiopLoadAxisToKfzw,
            onApplyYAxis = vm::applyKfmiopRpmAxisToKfzw,
        )
    } else {
        if (!switched && !useMulti && zw.isDs1MapSwitch && !zw.kfmiopIsScalar) {
            PageNotice("DS1 reads its switch maps, not native KFZW.", "kfzw-ds1-notice")
        }
        val warning = if (useMulti) zw.switchUpwardExtrapolationWarning else zw.singleUpwardExtrapolationWarning
        warning?.let {
            PageNotice(it, if (useMulti) "kfzw-switch-upward-extrap-warning" else "kfzw-upward-extrap-warning", StatusKind.Bad)
        }
    }
    TorqueMapTable(
        name = "$name · ° crank",
        original = original,
        map = output,
        edits = edits,
        dashed = if (state.med17 != null) pastFileAxis(original, output) else null,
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
    )
}

@Composable
private fun TorqueMapTable(
    name: String,
    map: Map3d?,
    original: Map3d?,
    tag: String,
    prefix: String = "$tag-calculated",
    edits: CellEdits? = null,
    onEdited: ((Map3d) -> Unit)? = null,
    onCommitted: ((List<MapCellCommit>) -> Unit)? = null,
    onReset: (() -> Unit)? = null,
    onMapPasted: ((Map3d) -> String?)? = null,
    dashed: ((Int, Int) -> Boolean)? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(name, style = TqTheme.typography.titleCard, color = TqTheme.colors.text)
        TypedCellActions(edits?.count ?: 0, tag, onReset)
    }
    if (map != null) {
        MapTable(
            map = map,
            editable = onEdited != null || onCommitted != null || onMapPasted != null,
            onMapChanged = onEdited,
            onCellsCommitted = onCommitted,
            onMapPasted = onMapPasted,
            testTagPrefix = prefix,
            typed = edits?.let { it::isTyped },
            ringed = cellChangedPredicate(original, map),
            dashed = dashed,
        )
    } else {
        Text("No data", style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2)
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
        horizontalArrangement = Arrangement.spacedBy(MxtDimens.space3),
        verticalArrangement = Arrangement.spacedBy(MxtDimens.space2),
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
        if (state.med17 == null) {
            KfzwTargetMaxLoadRow(zw, onSingleChange = vm::updateKfzwTargetMaxLoad, onSwitchChange = vm::updateKfzwSwitchTargetMaxLoad)
        }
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

private fun pastFileAxis(file: Map3d?, proposed: Map3d?, loadInCells: Boolean = false): ((Int, Int) -> Boolean)? {
    if (file == null || proposed == null) return null
    val topX = file.xAxis.lastOrNull() ?: return null
    val topY = file.yAxis.lastOrNull() ?: return null
    val fileLoad = file.zAxis.mapNotNull { it.maxOrNull() }.maxOrNull()
    return { row, column ->
        proposed.xAxis[column] > topX || proposed.yAxis[row] > topY ||
            (loadInCells && fileLoad != null && proposed.zAxis[row][column] > fileLoad)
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
            verticalArrangement = Arrangement.spacedBy(MxtDimens.space3),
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
