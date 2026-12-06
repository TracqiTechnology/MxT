package ui.screens.kfmiop

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import data.parser.xdf.SharedAxisQuery
import androidx.compose.ui.unit.dp
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.preferences.MapPreference
import data.preferences.bin.BinFilePreferences
import data.preferences.kfmiop.KfmiopPreferences
import data.preferences.SharedAxisPreferences
import data.writer.BinWriter
import domain.math.AxisRescaler
import domain.math.map.Map3d
import domain.model.kfmiop.Kfmiop
import domain.model.rlsol.Rlsol
import data.model.EcuPlatform
import data.preferences.platform.EcuPlatformPreference
import kotlinx.coroutines.delay
import kotlin.math.roundToInt
import ui.components.rememberTableDefinitions
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.MapAxis
import ui.components.MapPickerDialog
import ui.components.MapTable
import ui.components.ParameterField
import data.writer.SharedAxisBatch
import ui.components.BinWriteStatus
import ui.components.SharedAxisConfirmationText
import ui.components.confirmResamplesListedMaps
import ui.components.refuseUnreliableKpResample
import ui.components.sharedAxisSiblingPairs
import ui.components.BoundedWriteStatusLine
import ui.components.binWriteStatusOf
import ui.components.WriteTargetNote
import ui.components.binWriteStatusToDraft
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.writeLabel
import ui.components.writeQuestion
import data.project.draft.WriteTarget
import ui.components.valueAboveMaximumText
import ui.navigation.CalibrationTab
import ui.theme.ChartRed
import ui.theme.Primary

private enum class BoostUnit(val label: String) {
    PSI("PSI"),
    MBAR("mbar abs");

    fun convert(psiValue: Double): Double = when (this) {
        PSI -> psiValue
        MBAR -> psiValue / 0.0145038 + 1013.0
    }

    fun convertMap(map: Map3d): Map3d {
        if (this == PSI) return map
        val newZ = Array(map.zAxis.size) { r ->
            Array(map.zAxis[r].size) { c -> convert(map.zAxis[r][c]) }
        }
        return Map3d(map.xAxis, map.yAxis, newZ)
    }

    fun convertPoints(points: List<Pair<Double, Double>>): List<Pair<Double, Double>> {
        if (this == PSI) return points
        return points.map { (rpm, psi) -> Pair(rpm, convert(psi)) }
    }
}

private fun findMap(
    mapList: List<Pair<TableDefinition, Map3d>>,
    pref: MapPreference
): Pair<TableDefinition, Map3d>? {
    val selected = pref.getSelectedMap()
    return if (selected != null) {
        mapList.find {
            it.first.tableName == selected.first.tableName &&
                it.first.tableDescription == selected.first.tableDescription &&
                it.first.zAxis.unit == selected.first.zAxis.unit
        }
    } else null
}

@Composable
fun KfmiopScreen() {
    val mapList by BinParser.mapList.collectAsState()
    val tableDefinitions = rememberTableDefinitions()

    var showMapPicker by remember { mutableStateOf(false) }

    // Reactive map selection — recompose when user picks a new map
    var mapVersion by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) { KfmiopPreferences.mapChanged.collect { mapVersion++ } }
    val kfmiopPair = remember(mapList, mapVersion) { findMap(mapList, KfmiopPreferences) }
    val inputKfmiop = kfmiopPair?.second
    val platform = EcuPlatformPreference.platform

    // MED9 stores KFMIOP with RPM on x and load on y — the inverse of the algorithm
    // convention. Detect the stored orientation from axis metadata and normalize to
    // xAxis=load, yAxis=RPM before any calculation, display, or edit. ME7 passes through.
    val storedRpmOnX = remember(kfmiopPair, platform) {
        KfmiopAxisConvention.storedRpmOnX(kfmiopPair?.first, platform)
    }
    val normalizedKfmiop = remember(inputKfmiop, storedRpmOnX) {
        if (inputKfmiop != null) KfmiopAxisConvention.normalize(inputKfmiop, storedRpmOnX) else null
    }

    // Detect scalar KFMIOP (MED17/DS1: 1×1 map with empty axes)
    val isScalar = normalizedKfmiop != null && normalizedKfmiop.xAxis.isEmpty() && normalizedKfmiop.yAxis.isEmpty()
    val mapLabel = CalibrationTab.KFMIOP.labelFor(platform)

    // --- Scalar mode state (MED17/DS1) ---
    val currentScalarValue = if (isScalar) {
        normalizedKfmiop!!.zAxis.firstOrNull()?.firstOrNull() ?: 0.0
    } else 0.0

    var editedScalarValue by remember(currentScalarValue) {
        mutableStateOf(currentScalarValue.toString())
    }

    val scalarOutputMap = remember(editedScalarValue, kfmiopPair, isScalar) {
        if (isScalar) {
            val newValue = editedScalarValue.toDoubleOrNull() ?: currentScalarValue
            Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(newValue)))
        } else null
    }

    // --- 2D mode state (ME7 / non-DS1) ---
    var desiredMaxMapPressure by remember {
        mutableStateOf(KfmiopPreferences.maxMapPressure.toString())
    }
    var desiredMaxBoostPressure by remember {
        mutableStateOf(KfmiopPreferences.maxBoostPressure.toString())
    }

    val kfmiopResult = remember(normalizedKfmiop, desiredMaxMapPressure, desiredMaxBoostPressure, isScalar) {
        if (!isScalar && normalizedKfmiop != null) {
            val maxMapPressureVal = desiredMaxMapPressure.toDoubleOrNull() ?: KfmiopPreferences.maxMapPressure
            val maxBoostPressureVal = desiredMaxBoostPressure.toDoubleOrNull() ?: KfmiopPreferences.maxBoostPressure

            // Must stay the inverse of Kfmiop.loadToPressure (same pu and ps conditions)
            val maxMapSensorLoad = Rlsol.rlsol(Kfmiop.AMBIENT_PRESSURE_MBAR, maxMapPressureVal, 0.0, 96.0, 0.106, maxMapPressureVal)
            val maxBoostPressureLoad = Rlsol.rlsol(Kfmiop.AMBIENT_PRESSURE_MBAR, maxBoostPressureVal, 0.0, 96.0, 0.106, maxBoostPressureVal)
            Kfmiop.calculateKfmiop(normalizedKfmiop, maxMapSensorLoad, maxBoostPressureLoad)
        } else null
    }

    // Editable Y-axis (RPM breakpoints) for output KFMIOP
    var editedYAxis by remember(normalizedKfmiop, isScalar) {
        mutableStateOf(
            if (!isScalar && normalizedKfmiop != null && normalizedKfmiop.yAxis.isNotEmpty())
                arrayOf(normalizedKfmiop.yAxis.copyOf())
            else arrayOf(emptyArray<Double>())
        )
    }

    // Rescale output when Y-axis is edited
    val yAxisRescaleResult = remember(kfmiopResult, editedYAxis, isScalar) {
        if (isScalar) return@remember null
        val output = kfmiopResult?.outputKfmiop ?: return@remember null
        val hasYAxisEdit = editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty()
        if (!hasYAxisEdit) return@remember null
        try {
            AxisRescaler.rescaleMap(output, newYAxis = editedYAxis[0])
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    val finalOutputKfmiop = yAxisRescaleResult?.rescaledMap ?: kfmiopResult?.outputKfmiop

    // Torque is stored as an integer, 99.998 % at most on 404E. A calculated
    // cell more than one 16-bit count above that means the target does not fit
    // the torque scale: refuse the write and name the cells; clamping them would
    // silently change the torque model (bug #15 follow-up). A cell at most one
    // count above is 100 % against a scale that ends one count short of it
    // (MAP sensor max = boost max): it is written as the maximum, and the
    // write section says so.
    val zEncoding = remember(kfmiopPair) {
        kfmiopPair?.first?.zAxis?.let { z ->
            runCatching { BinWriter.encodableRange(z) }.getOrNull()?.let { range ->
                TorqueEncoding(range.endInclusive, z.sizeBits)
            }
        }
    }
    val torqueRefusal: String? = remember(finalOutputKfmiop, zEncoding, mapLabel, isScalar) {
        val map = finalOutputKfmiop
        if (isScalar || map == null || zEncoding == null) null
        else torqueAboveMaximumRefusal(map, zEncoding, mapLabel)
    }
    val writableKfmiop = remember(finalOutputKfmiop, zEncoding, torqueRefusal, isScalar) {
        val map = finalOutputKfmiop
        if (isScalar || map == null || zEncoding == null || torqueRefusal != null) map
        else atEncodableMaximum(map, zEncoding.max)
    }
    val atMaximumNotice: String? = remember(finalOutputKfmiop, zEncoding, torqueRefusal, isScalar) {
        val map = finalOutputKfmiop
        if (isScalar || map == null || zEncoding == null || torqueRefusal != null) null
        else writtenAtMaximumNotice(map, zEncoding)
    }

    LaunchedEffect(finalOutputKfmiop) {
        SharedAxisPreferences.setKfmiopCalculatedMap(finalOutputKfmiop)
    }

    // Emit Y-axis edits for cross-screen sync
    LaunchedEffect(editedYAxis) {
        if (!isScalar && editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty()) {
            SharedAxisPreferences.setKfmiopEditedYAxis(editedYAxis[0])
        }
    }

    // Emit output X-axis (load) for KFZW/KFZWOP sync
    LaunchedEffect(finalOutputKfmiop) {
        val xAxis = finalOutputKfmiop?.xAxis
        if (!isScalar && xAxis != null && xAxis.isNotEmpty()) {
            SharedAxisPreferences.setKfmiopEditedXAxis(xAxis)
        }
    }

    // Collect Y-axis edits from KFMIRL for sync
    val kfmirlSyncYAxis by SharedAxisPreferences.kfmirlEditedYAxis.collectAsState(initial = null)

    // Boost comparison chart data — peak boost per RPM
    val boostChartData = remember(kfmiopResult) {
        val result = kfmiopResult ?: return@remember Pair(emptyList<Pair<Double, Double>>(), emptyList<Pair<Double, Double>>())
        val inputBoost = result.inputBoost
        val outputBoost = result.outputBoost

        val currentPeaks = inputBoost.yAxis.mapIndexedNotNull { i, rpm ->
            if (i < inputBoost.zAxis.size) {
                val peakBoost = inputBoost.zAxis[i].maxOrNull() ?: 0.0
                Pair(rpm, peakBoost)
            } else null
        }
        val targetPeaks = outputBoost.yAxis.mapIndexedNotNull { i, rpm ->
            if (i < outputBoost.zAxis.size) {
                val peakBoost = outputBoost.zAxis[i].maxOrNull() ?: 0.0
                Pair(rpm, peakBoost)
            } else null
        }
        Pair(currentPeaks, targetPeaks)
    }

    // Write prerequisites — scalar mode uses scalarOutputMap, 2D uses kfmiopResult
    val binFile by BinFilePreferences.file.collectAsState()
    val writeTarget = rememberWriteTarget()
    val binLoaded = binFile.exists() && binFile.isFile
    val kfmiopMapConfigured = kfmiopPair != null
    val canWrite = binLoaded && kfmiopMapConfigured && torqueRefusal == null && (
        if (isScalar) scalarOutputMap != null
        else finalOutputKfmiop != null
    )

    var showWriteConfirmation by remember { mutableStateOf(false) }
    var writeStatus by remember { mutableStateOf<BinWriteStatus>(BinWriteStatus.Idle) }
    var selectedTab by remember { mutableStateOf(0) }

    // Success auto-hides; an error stays visible until the next write attempt
    // so the reason can actually be read (bug #15).
    LaunchedEffect(writeStatus) {
        if (writeStatus == BinWriteStatus.Success) {
            delay(3000)
            writeStatus = BinWriteStatus.Idle
        }
    }

    // Dialogs
    if (showMapPicker) {
        MapPickerDialog(
            title = "Select $mapLabel Map",
            tableDefinitions = tableDefinitions,
            initialValue = kfmiopPair?.first,
            onSelected = { KfmiopPreferences.setSelectedMap(it) },
            onDismiss = { showMapPicker = false },
            initialFilter = CalibrationTab.KFMIOP.label
        )
    }

    if (showWriteConfirmation) {
        val writeDialogTitle = writeTarget.writeQuestion(if (isScalar) "Max Load Ceiling" else mapLabel)
        val writeDialogText = if (isScalar) {
            "Are you sure you want to write the max load ceiling to the binary?"
        } else {
            "Are you sure you want to write $mapLabel to the binary?"
        }
        val outputMap = if (isScalar) scalarOutputMap else writableKfmiop
        val tableDef = kfmiopPair?.first
        // Restore the binary's stored axis convention (RPM on x for MED9)
        // before writing; scalar maps are never swapped.
        val writeMap = if (outputMap != null && !isScalar) {
            KfmiopAxisConvention.denormalize(outputMap, storedRpmOnX)
        } else outputMap
        val sharedAxisImpacts = remember(writeMap, tableDef, tableDefinitions) {
            if (writeMap != null && tableDef != null) {
                SharedAxisQuery.affectedTables(tableDefinitions, tableDef, writeMap, kfmiopPair?.second)
            } else emptyList()
        }
        // The batch Yes submits; the dialog's wording is derived from it.
        val confirmBatch: (() -> List<Pair<TableDefinition, Map3d>>)? =
            if (writeMap != null && tableDef != null) {
                {
                    val batch = SharedAxisBatch.build(tableDef to writeMap, sharedAxisSiblingPairs(sharedAxisImpacts))
                    refuseUnreliableKpResample(batch, listOf(tableDef))
                }
            } else null
        val listedMapsResampled = remember(sharedAxisImpacts, writeMap, tableDef) {
            confirmResamplesListedMaps(sharedAxisImpacts, confirmBatch)
        }
        AlertDialog(
            onDismissRequest = { showWriteConfirmation = false },
            title = { Text(writeDialogTitle) },
            text = {
                SharedAxisConfirmationText(
                    baseText = writeDialogText,
                    impacts = sharedAxisImpacts,
                    listedMapsResampled = listedMapsResampled
                )
            },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = {
                        showWriteConfirmation = false
                        if (confirmBatch != null && torqueRefusal == null) {
                            writeStatus = binWriteStatusToDraft { draftBin ->
                                BinWriter.writeBatch(draftBin, confirmBatch())
                            }
                        }
                    }
                ) { Text(if (sharedAxisImpacts.isEmpty()) "Yes" else "Write anyway") }
            },
            dismissButton = {
                TextButton(onClick = { showWriteConfirmation = false }) { Text("No") }
            }
        )
    }

    // Main layout: Configure -> Compare -> Write
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // DS1 note for MED17 users
        if (EcuPlatformPreference.platform == EcuPlatform.MED17) {
            Surface(
                shape = MaterialTheme.shapes.small,
                tonalElevation = 1.dp,
                color = MaterialTheme.colorScheme.tertiaryContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    "ℹ DS1 Note: DS1 reduces $mapLabel/KFLMIRL to scalar values and bypasses " +
                        "the native torque model. Load values are maxed out; only boost pressure " +
                        "acts as the torque regulator. Use this as a simple inverse calculator " +
                        "if adjusting the maximum load ceiling.",
                    modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer
                )
            }
        }

        // Scalar mode: simplified UI for DS1 max load ceiling
        if (isScalar) {
            ScalarConfigurationCard(
                currentValue = currentScalarValue,
                editedValue = editedScalarValue,
                onEditedValueChange = { editedScalarValue = it },
                mapLabel = mapLabel
            )

            // Spacer fills the comparison area
            Box(modifier = Modifier.weight(1f)) {
                Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        "$mapLabel is a scalar on this ECU (DS1). " +
                            "Edit the max load ceiling above and write to binary.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            // 2D mode: full pressure calculator (ME7 / non-DS1)
            ConfigurationCard(
                analyzedMaxMapPressure = kfmiopResult?.maxMapSensorPressure,
                analyzedMaxBoostPressure = kfmiopResult?.maxBoostPressure,
                desiredMaxMapPressure = desiredMaxMapPressure,
                desiredMaxBoostPressure = desiredMaxBoostPressure,
                onDesiredMaxMapPressureChange = {
                    desiredMaxMapPressure = it
                    it.toDoubleOrNull()?.let { v -> KfmiopPreferences.maxMapPressure = v }
                },
                onDesiredMaxBoostPressureChange = {
                    desiredMaxBoostPressure = it
                    it.toDoubleOrNull()?.let { v -> KfmiopPreferences.maxBoostPressure = v }
                },
                mapDefinitionName = kfmiopPair?.first?.tableName,
                onSelectMap = { showMapPicker = true },
                editedYAxis = editedYAxis,
                onYAxisChanged = { editedYAxis = it },
                extrapolatedCount = yAxisRescaleResult?.extrapolatedCount ?: 0,
                totalCells = yAxisRescaleResult?.totalCells ?: 0,
                mapLabel = mapLabel,
                syncYAxis = kfmirlSyncYAxis,
                onApplySyncYAxis = { syncAxis -> editedYAxis = arrayOf(syncAxis) }
            )

            ComparisonArea(
                modifier = Modifier.weight(1f),
                selectedTab = selectedTab,
                onTabSelected = { selectedTab = it },
                inputKfmiop = normalizedKfmiop,
                kfmiopResult = kfmiopResult,
                finalOutputKfmiop = finalOutputKfmiop,
                currentPeakBoost = boostChartData.first,
                targetPeakBoost = boostChartData.second
            )
        }

        WriteToBinarySection(
            binLoaded = binLoaded,
            binFileName = if (binLoaded) binFile.name else null,
            kfmiopMapConfigured = kfmiopMapConfigured,
            kfmiopMapName = kfmiopPair?.first?.tableName,
            canWrite = canWrite,
            writeTarget = writeTarget,
            writeStatus = if (torqueRefusal != null) BinWriteStatus.Error(torqueRefusal) else writeStatus,
            refused = torqueRefusal != null,
            atMaximumNotice = atMaximumNotice,
            onWriteClick = { showWriteConfirmation = true },
            mapLabel = mapLabel,
            isScalar = isScalar
        )
    }
}

/** One count of a 16-bit torque cell, in percent: the most a cell may exceed the maximum and still be written. */
private const val TORQUE_COUNT_PERCENT = 100.0 / 65536

/** What the torque cells can hold: up to [max] percent, in [bits]-bit counts. */
private class TorqueEncoding(val max: Double, val bits: Int)

/** [map] with every cell above [max] lowered to it; only for maps that are not refused. */
private fun atEncodableMaximum(map: Map3d, max: Double): Map3d =
    Map3d(map.xAxis, map.yAxis, Array(map.zAxis.size) { r -> Array(map.zAxis[r].size) { c -> minOf(map.zAxis[r][c], max) } })

/** The write section's line about the cells [atEncodableMaximum] lowers; null when there are none. */
private fun writtenAtMaximumNotice(map: Map3d, encoding: TorqueEncoding): String? {
    val above = map.zAxis.flatMap { row -> row.filter { it > encoding.max + 1e-9 } }
    if (above.isEmpty()) return null
    val shown = above.map { valueAboveMaximumText(it, encoding.max) }
    val value = if (shown.distinct().size == 1) "${shown.first()} %"
    else "up to ${valueAboveMaximumText(above.max(), encoding.max)} %"
    val cells = if (above.size == 1) "cell" else "cells"
    return "${above.size} $cells at $value written as ${"%.3f".format(encoding.max)} %, " +
        "the ${encoding.bits}-bit maximum"
}

/**
 * Why a calculated KFMIOP cannot be written, naming every torque cell above the
 * encodable maximum, or null when none is more than [TORQUE_COUNT_PERCENT] above it. [map]
 * is in the normalised convention (RPM on y, load on x).
 */
private fun torqueAboveMaximumRefusal(map: Map3d, encoding: TorqueEncoding, mapLabel: String): String? {
    val max = encoding.max
    // "None above" rather than "all within": the NaN cells of an all-zero map are neither.
    if (map.zAxis.none { row -> row.any { it > max + TORQUE_COUNT_PERCENT + 1e-9 } }) return null
    val cells = map.zAxis.indices.flatMap { r ->
        map.zAxis[r].indices.filter { map.zAxis[r][it] > max + 1e-9 }.map { c ->
            val rpm = map.yAxis[r]
            val rpmText = if (rpm % 1.0 == 0.0) rpm.toLong().toString() else "%.2f".format(rpm)
            "($rpmText rpm, ${"%.1f".format(map.xAxis[c])} % load) = " +
                "${valueAboveMaximumText(map.zAxis[r][c], max)} %"
        }
    }
    return "Calculated $mapLabel torque exceeds the maximum encodable ${"%.3f".format(max)} % " +
        "in ${cells.size} cell(s). $mapLabel torque is normalised to MDNORM, which sets the " +
        "torque scale: check MDNORM or reduce the target boost. Cells: ${cells.joinToString("; ")}"
}

@Composable
private fun ScalarConfigurationCard(
    currentValue: Double,
    editedValue: String,
    onEditedValueChange: (String) -> Unit,
    mapLabel: String = "KFMIOP"
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "$mapLabel — Max Load Ceiling",
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = "DS1 uses a single scalar value as the maximum load ceiling. " +
                    "Adjust the target value to raise/lower the ceiling.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 12.dp)
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Current Value", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    ParameterField(
                        value = "%.2f".format(currentValue),
                        onValueChange = {},
                        label = "%",
                        tooltip = "Current max load ceiling from the BIN (read-only).",
                        readOnly = true,
                        textStyle = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.width(180.dp).height(56.dp)
                    )
                }

                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                    contentDescription = "transforms to",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp)
                )

                Column(modifier = Modifier.weight(1f)) {
                    Text("Target Value", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary)
                    ParameterField(
                        value = editedValue,
                        onValueChange = onEditedValueChange,
                        label = "%",
                        tooltip = "Target max load ceiling. DS1 OTS is typically ~400%. " +
                            "High-power builds may need 450-470%.",
                        readOnly = false,
                        textStyle = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.width(180.dp).height(56.dp)
                    )
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

            // Rlsol-based boost → load ceiling helper
            var boostPressureInput by remember { mutableStateOf("") }
            val suggestedLoad = remember(boostPressureInput) {
                val pressure = boostPressureInput.toDoubleOrNull()
                if (pressure != null && pressure > 0) {
                    Rlsol.rlsol(1013.0, pressure, 20.0, 90.0, 0.106, pressure)
                } else null
            }

            Text(
                text = "Boost \u2192 Load Helper",
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(bottom = 4.dp)
            )
            Text(
                text = "Enter desired manifold pressure to calculate the corresponding load ceiling.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 8.dp)
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ParameterField(
                    value = boostPressureInput,
                    onValueChange = { boostPressureInput = it },
                    label = "Boost (mbar abs)",
                    tooltip = "Target manifold absolute pressure in mbar (e.g. 3500 for ~2.5 bar boost).",
                    readOnly = false,
                    textStyle = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.width(180.dp).height(56.dp)
                )

                if (suggestedLoad != null) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                        contentDescription = "yields",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp)
                    )
                    Text(
                        text = "\u2248 ${"%.1f".format(suggestedLoad)}%",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    TextButton(onClick = {
                        onEditedValueChange("%.2f".format(suggestedLoad))
                    }) {
                        Text("Apply")
                    }
                }
            }
        }
    }
}

/**
 * An analyzed pressure to the nearest mbar: a map written for 5200 mbar reads back 5199.886 off its
 * counts. Blank when there is none, as for an all-zero map, where it is 0 / 0.
 */
private fun analyzedPressureText(mbar: Double?): String =
    mbar?.takeIf { it.isFinite() }?.roundToInt()?.toString() ?: ""

@Composable
private fun ConfigurationCard(
    analyzedMaxMapPressure: Double?,
    analyzedMaxBoostPressure: Double?,
    desiredMaxMapPressure: String,
    desiredMaxBoostPressure: String,
    onDesiredMaxMapPressureChange: (String) -> Unit,
    onDesiredMaxBoostPressureChange: (String) -> Unit,
    mapDefinitionName: String?,
    onSelectMap: () -> Unit,
    editedYAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    onYAxisChanged: (Array<Array<Double>>) -> Unit = {},
    extrapolatedCount: Int = 0,
    totalCells: Int = 0,
    mapLabel: String = "KFMIOP",
    syncYAxis: Array<Double>? = null,
    onApplySyncYAxis: (Array<Double>) -> Unit = {}
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "KFMIOP Calculator",
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = "Rescale optimal torque table for upgraded MAP sensor",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 12.dp)
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                PressureColumn(
                    title = "Current (Analyzed)",
                    titleColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    mapPressure = analyzedPressureText(analyzedMaxMapPressure),
                    boostPressure = analyzedPressureText(analyzedMaxBoostPressure),
                    editable = false,
                    onMapPressureChange = {},
                    onBoostPressureChange = {},
                    modifier = Modifier.weight(1f)
                )

                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                    contentDescription = "transforms to",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp)
                )

                PressureColumn(
                    title = "Target (Desired)",
                    titleColor = MaterialTheme.colorScheme.primary,
                    mapPressure = desiredMaxMapPressure,
                    boostPressure = desiredMaxBoostPressure,
                    editable = true,
                    onMapPressureChange = onDesiredMaxMapPressureChange,
                    onBoostPressureChange = onDesiredMaxBoostPressureChange,
                    modifier = Modifier.weight(1f),
                    testTagPrefix = "kfmiop-target"
                )
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Map Definition:",
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = mapDefinitionName ?: "No Definition Selected",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(onClick = onSelectMap) {
                    Text("Select Map")
                }
            }

            // Y-axis (RPM) editing
            if (editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty()) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(bottom = 4.dp)
                ) {
                    Text(
                        text = "$mapLabel RPM Axis (Editable)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "(defines the output RPM breakpoints)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                MapAxis(
                    data = editedYAxis,
                    editable = true,
                    onDataChanged = onYAxisChanged,
                    testTagPrefix = "kfmiop-output-y"
                )
            }

            // Extrapolation warning
            if (extrapolatedCount > 0) {
                Spacer(modifier = Modifier.height(8.dp))
                Surface(
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = "Extrapolation notice",
                            tint = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "$extrapolatedCount of $totalCells cells were extrapolated beyond the original axis range — edge values were held constant",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                    }
                }
            }

            // Sync banner from KFMIRL
            if (syncYAxis != null && syncYAxis.isNotEmpty() &&
                editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty() &&
                !syncYAxis.contentEquals(editedYAxis[0])) {
                Spacer(modifier = Modifier.height(8.dp))
                Surface(
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(12.dp)
                    ) {
                        Text(
                            text = "KFMIRL RPM axis was edited.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { onApplySyncYAxis(syncYAxis) }) {
                            Text("Apply to $mapLabel")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PressureColumn(
    title: String,
    titleColor: androidx.compose.ui.graphics.Color,
    mapPressure: String,
    boostPressure: String,
    editable: Boolean,
    onMapPressureChange: (String) -> Unit,
    onBoostPressureChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    testTagPrefix: String? = null
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            color = titleColor
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("MAP Sensor Max:", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            ParameterField(
                value = mapPressure,
                onValueChange = onMapPressureChange,
                label = "mbar",
                tooltip = "Maximum pressure the MAP sensor can measure (mbar absolute). Sets the upper axis limit for the KFMIOP table. A 4-bar sensor = 4000 mbar, 3.5-bar = 3500 mbar.",
                readOnly = !editable,
                textStyle = MaterialTheme.typography.bodySmall,
                modifier = Modifier.width(130.dp).height(56.dp)
                    .let { m -> testTagPrefix?.let { m.testTag("$it-map-pressure") } ?: m }
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("Boost Pressure Max:", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            ParameterField(
                value = boostPressure,
                onValueChange = onBoostPressureChange,
                label = "mbar",
                tooltip = "Maximum boost pressure target (mbar absolute). Sets the top of the KFMIOP suggested correction range. Should be ≤ MAP sensor max and within turbo limits.",
                readOnly = !editable,
                textStyle = MaterialTheme.typography.bodySmall,
                modifier = Modifier.width(130.dp).height(56.dp)
                    .let { m -> testTagPrefix?.let { m.testTag("$it-boost-pressure") } ?: m }
            )
        }
    }
}

@Composable
private fun ComparisonArea(
    modifier: Modifier = Modifier,
    selectedTab: Int,
    onTabSelected: (Int) -> Unit,
    inputKfmiop: Map3d?,
    kfmiopResult: Kfmiop?,
    finalOutputKfmiop: Map3d?,
    currentPeakBoost: List<Pair<Double, Double>>,
    targetPeakBoost: List<Pair<Double, Double>>
) {
    var boostUnit by remember { mutableStateOf(BoostUnit.PSI) }

    Column(modifier = modifier) {
        PrimaryTabRow(selectedTabIndex = selectedTab) {
            Tab(
                selected = selectedTab == 0,
                onClick = { onTabSelected(0) },
                text = { Text("Torque") }
            )
            Tab(
                selected = selectedTab == 1,
                onClick = { onTabSelected(1) },
                text = { Text("Boost") }
            )
            Tab(
                selected = selectedTab == 2,
                onClick = { onTabSelected(2) },
                text = { Text("Boost Comparison") }
            )
        }

        when (selectedTab) {
            0 -> {
                if (finalOutputKfmiop != null) {
                    OutputAxisBanner(outputKfmiop = finalOutputKfmiop)
                }
                SideBySideTables(
                    inputLabel = "KFMIOP (Current)",
                    inputMap = inputKfmiop,
                    outputLabel = "KFMIOP (Rescaled)",
                    outputMap = finalOutputKfmiop,
                    modifier = Modifier.fillMaxWidth().weight(1f)
                )
            }
            1 -> {
                BoostUnitToggle(boostUnit) { boostUnit = it }
                SideBySideTables(
                    inputLabel = "Boost (Current) — ${boostUnit.label}",
                    inputMap = kfmiopResult?.inputBoost?.let { boostUnit.convertMap(it) },
                    outputLabel = "Boost (Rescaled) — ${boostUnit.label}",
                    outputMap = kfmiopResult?.outputBoost?.let { boostUnit.convertMap(it) },
                    modifier = Modifier.fillMaxWidth().weight(1f)
                )
            }
            2 -> {
                BoostUnitToggle(boostUnit) { boostUnit = it }
                BoostComparisonChart(
                    currentPeakBoost = boostUnit.convertPoints(currentPeakBoost),
                    targetPeakBoost = boostUnit.convertPoints(targetPeakBoost),
                    yAxisLabel = boostUnit.label,
                    modifier = Modifier.fillMaxWidth().weight(1f).padding(8.dp)
                )
            }
        }
    }
}

@Composable
private fun OutputAxisBanner(outputKfmiop: Map3d) {
    Surface(
        shape = MaterialTheme.shapes.small,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Rescaled Load Axis",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "(shared with KFZWOP, KFZW)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(4.dp))
            val xAxisData = remember(outputKfmiop) {
                arrayOf(outputKfmiop.xAxis.copyOf())
            }
            MapAxis(
                data = xAxisData,
                editable = false,
                testTagPrefix = "kfmiop-shared-x"
            )
        }
    }
}

@Composable
private fun SideBySideTables(
    inputLabel: String,
    inputMap: Map3d?,
    outputLabel: String,
    outputMap: Map3d?,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Input (current)
        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            Text(
                text = inputLabel,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 4.dp)
            )
            if (inputMap != null) {
                Box(modifier = Modifier.fillMaxSize()) {
                    MapTable(
                        map = inputMap,
                        editable = false,
                        testTagPrefix = "kfmiop-input"
                    )
                }
            } else {
                Text("No map loaded", style = MaterialTheme.typography.bodyMedium)
            }
        }

        // Output (rescaled)
        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            Text(
                text = outputLabel,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(vertical = 4.dp)
            )
            if (outputMap != null) {
                Box(modifier = Modifier.fillMaxSize()) {
                    MapTable(
                        map = outputMap,
                        editable = false,
                        testTagPrefix = "kfmiop-output"
                    )
                }
            } else {
                Text("No data", style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun BoostUnitToggle(selected: BoostUnit, onSelected: (BoostUnit) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("Unit:", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(end = 8.dp))
        SingleChoiceSegmentedButtonRow {
            BoostUnit.entries.forEachIndexed { index, unit ->
                SegmentedButton(
                    selected = selected == unit,
                    onClick = { onSelected(unit) },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = BoostUnit.entries.size)
                ) {
                    Text(unit.label, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
private fun BoostComparisonChart(
    currentPeakBoost: List<Pair<Double, Double>>,
    targetPeakBoost: List<Pair<Double, Double>>,
    yAxisLabel: String = "PSI",
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier) {
        LineChart(
            series = listOf(
                ChartSeries(
                    name = "Current Peak Boost",
                    points = currentPeakBoost,
                    color = Primary
                ),
                ChartSeries(
                    name = "Target Peak Boost",
                    points = targetPeakBoost,
                    color = ChartRed
                )
            ),
            title = "Peak Boost Comparison",
            xAxisLabel = "RPM",
            yAxisLabel = yAxisLabel
        )
    }
}

@Composable
private fun WriteToBinarySection(
    binLoaded: Boolean,
    binFileName: String?,
    kfmiopMapConfigured: Boolean,
    kfmiopMapName: String?,
    canWrite: Boolean,
    writeTarget: WriteTarget,
    writeStatus: BinWriteStatus,
    refused: Boolean,
    atMaximumNotice: String?,
    onWriteClick: () -> Unit,
    mapLabel: String = "KFMIOP",
    isScalar: Boolean = false
) {
    val writeButtonText = writeTarget.writeLabel(if (isScalar) "Max Load Ceiling" else mapLabel)

    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Write to Binary",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(bottom = 12.dp)
            )

            PrerequisiteRow(
                label = "BIN file",
                detail = if (binLoaded) binFileName!! else "Not loaded",
                met = binLoaded
            )

            PrerequisiteRow(
                label = "$mapLabel map",
                detail = if (kfmiopMapConfigured) kfmiopMapName!! else "Not configured",
                met = kfmiopMapConfigured
            )

            Spacer(modifier = Modifier.height(12.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = onWriteClick,
                    enabled = canWrite && writeTarget.isWritable,
                    modifier = Modifier.testTag("kfmiop-write-button")
                ) {
                    Text(writeButtonText)
                }

                Spacer(modifier = Modifier.width(12.dp))

                BoundedWriteStatusLine(
                    status = writeStatus,
                    modifier = Modifier.testTag("kfmiop-write-status")
                )
            }

            WriteTargetNote(writeTarget)

            if (atMaximumNotice != null) {
                Text(
                    text = atMaximumNotice,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }

            if (!canWrite && !refused) {
                val message = when {
                    !binLoaded && !kfmiopMapConfigured -> "Load a BIN file and select the $mapLabel map definition."
                    !binLoaded -> "Load a BIN file to write."
                    else -> "Select the $mapLabel map definition above."
                }
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
    }
}

@Composable
private fun PrerequisiteRow(label: String, detail: String, met: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (met) Icons.Default.Check else Icons.Default.Warning,
            contentDescription = if (met) "Ready" else "Not ready",
            tint = if (met) MaterialTheme.colorScheme.tertiary
            else MaterialTheme.colorScheme.error,
            modifier = Modifier.size(16.dp)
        )

        Spacer(modifier = Modifier.width(8.dp))

        Text(
            text = "$label:",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.width(100.dp)
        )

        Text(
            text = detail,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
