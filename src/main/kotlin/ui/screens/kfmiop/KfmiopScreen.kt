package ui.screens.kfmiop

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
import androidx.compose.ui.unit.dp
import data.project.draft.WriteTarget
import di.rememberKfmiopViewModel
import domain.math.map.Map3d
import domain.model.kfmiop.Kfmiop
import domain.model.me7.MonitorMap
import domain.model.me7.MonitorTable
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.BoundedWriteStatusLine
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.MapAxis
import ui.components.MapPickerDialog
import ui.components.MapTable
import ui.components.ParameterField
import ui.components.SettingsAndComparison
import ui.components.SharedAxisConfirmationText
import ui.components.WriteStatusLine
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqSegmented
import ui.components.writeLabel
import ui.components.writeQuestion
import ui.navigation.CalibrationTab
import ui.screens.logs.LogTool
import ui.screens.logs.rememberToolLogs
import ui.theme.ChartRed
import ui.theme.Primary
import java.util.Locale
import kotlin.math.ceil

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

private fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

/**
 * KFMIOP / KFLMIOP torque-model rescaling screen.
 *
 * Pure declarative Compose view backed by [KfmiopViewModel] (injected via Koin `CarScope`
 * or supplied explicitly in fake-backed tests). Contains zero direct calls to `BinParser`,
 * `BinWriter`, `KfmiopPreferences`, `PlsolPreferences`, `SharedAxisPreferences`,
 * `ProfileManager`, `Med17LogParser`, or `CurrentProject`.
 */
@Composable
fun KfmiopScreen(
    viewModel: KfmiopViewModel? = null
) {
    val vm = viewModel ?: rememberKfmiopViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()

    var showMapPicker by remember { mutableStateOf(false) }
    var confirmMonitor by remember { mutableStateOf<MonitorTable?>(null) }
    var monitorMap by remember { mutableStateOf<MonitorMap?>(null) }
    var selectedTab by remember { mutableStateOf(0) }

    val med17ToolLogs = if (state.usesAdaptiveVeModel) rememberToolLogs(LogTool.PLSOL) else null
    LaunchedEffect(med17ToolLogs?.signature) {
        vm.syncMed17Logs(med17ToolLogs?.signature, med17ToolLogs?.files.orEmpty())
    }

    val writeStatus = state.writeOutcome.toWriteStatus()
    LaunchedEffect(state.writeOutcome) {
        if (state.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccessWriteOutcome()
        }
    }
    for (map in MonitorMap.entries) {
        val outcome = state.monitorOutcomes[map]
        LaunchedEffect(map, outcome) {
            if (outcome is BinWriteOutcome.Success) {
                delay(3000)
                vm.clearSuccessMonitorOutcome(map)
            }
        }
    }

    // Dialogs
    if (showMapPicker) {
        MapPickerDialog(
            title = "Select ${state.mapLabel} Map",
            tableDefinitions = state.tableDefinitions,
            initialValue = state.kfmiopPair?.first,
            onSelected = { vm.selectKfmiopMap(it) },
            onDismiss = { showMapPicker = false },
            initialFilter = CalibrationTab.KFMIOP.label
        )
    }

    state.pendingWrite?.let { pending ->
        AlertDialog(
            onDismissRequest = { vm.dismissWrite() },
            title = { Text(pending.title) },
            text = {
                SharedAxisConfirmationText(
                    baseText = pending.baseText,
                    impacts = pending.plan.impacts,
                    listedMapsResampled = pending.plan.listedMapsResampled,
                    listEntries = pending.plan.listEntries
                )
            },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = { vm.confirmWrite() }
                ) { Text(if (pending.plan.impacts.isEmpty()) "Yes" else "Write anyway") }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissWrite() }) { Text("No") }
            }
        )
    }

    confirmMonitor?.takeIf { it in state.monitor }?.let { table ->
        AlertDialog(
            onDismissRequest = { confirmMonitor = null },
            title = { Text(writeTarget.writeQuestion(table.definition.tableName)) },
            text = { Text("${table.changedCells} cell(s) change.") },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = {
                        confirmMonitor = null
                        vm.writeMonitor(table)
                    }
                ) { Text("Yes") }
            },
            dismissButton = { TextButton(onClick = { confirmMonitor = null }) { Text("No") } }
        )
    }

    // Main layout: Configure -> Compare -> Write
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        state.platformWriteBlockedReason?.let { blockedReason ->
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth().testTag("kfmiop-platform-unsupported")
            ) {
                Text(
                    blockedReason,
                    modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }
        if (state.isScalar) {
            ScalarConfigurationCard(
                currentValue = state.currentScalarValue,
                editedValue = state.editedScalarValue,
                onEditedValueChange = { vm.updateEditedScalarValue(it) },
                boostPressureInput = state.scalarBoostPressureInput,
                onBoostPressureInputChange = { vm.updateScalarBoostPressureInput(it) },
                suggestedLoad = state.suggestedScalarLoad,
                onApplySuggestedLoad = { vm.applySuggestedScalarLoad() },
                usesAdaptiveVeModel = state.usesAdaptiveVeModel,
                mapLabel = state.mapLabel
            )

            Box(modifier = Modifier.weight(1f)) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        "${state.mapLabel} is a single value in this BIN.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            SettingsAndComparison(
                modifier = Modifier.weight(1f),
                minComparisonHeight = 380.dp,
                settings = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ConfigurationCard(
                            analyzedMaxMapPressure = state.kfmiopResult?.maxMapSensorPressure,
                            analyzedMaxBoostPressure = state.kfmiopResult?.maxBoostPressure,
                            desiredMaxMapPressure = state.desiredMaxMapPressure,
                            desiredMaxBoostPressure = state.desiredMaxBoostPressure,
                            onDesiredMaxMapPressureChange = { vm.updateDesiredMaxMapPressure(it) },
                            onDesiredMaxBoostPressureChange = { vm.updateDesiredMaxBoostPressure(it) },
                            mapDefinitionName = state.kfmiopMapName,
                            onSelectMap = { showMapPicker = true },
                            editedYAxis = state.editedYAxis,
                            onYAxisChanged = { vm.updateEditedYAxis(it) },
                            extrapolatedCount = state.extrapolatedCount,
                            totalCells = state.totalCells,
                            mapLabel = state.mapLabel,
                            syncYAxis = state.kfmirlSyncYAxis,
                            onApplySyncYAxis = { vm.applySyncYAxis(it) },
                            hack5120 = state.hack5120
                        )
                        if (state.supportsMdnormScaling) {
                            MdnormAndPlsolCard(
                                state = state,
                                onTargetMdnormChange = { vm.updateTargetMdnormText(it) },
                                onAutoFitMdnorm = { vm.autoFitMdnorm() },
                                onSetMed17PlsolModel = { vm.setUseMed17PlsolModel(it) },
                                onApplyLogPlsol = { vm.applyLogPlsolModel() },
                                onFitLogBoost = { vm.fitBoostFromLog() }
                            )
                        }
                        state.monitor.filter { it.changedCells > 0 }.takeIf { it.isNotEmpty() }?.let { off ->
                            MonitorWarning(off, onShow = {
                                monitorMap = off.first().map
                                selectedTab = MONITOR_TAB
                            })
                        }
                    }
                },
                comparison = {
                    ComparisonArea(
                        modifier = Modifier.fillMaxSize(),
                        selectedTab = selectedTab,
                        onTabSelected = { selectedTab = it },
                        inputKfmiop = state.normalizedKfmiop,
                        kfmiopResult = state.kfmiopResult,
                        finalOutputKfmiop = state.finalOutputKfmiop,
                        finalOutputBoost = state.finalOutputBoost,
                        currentPeakBoost = state.currentPeakBoost,
                        targetPeakBoost = state.targetPeakBoost,
                        monitor = state.monitor.takeIf { it.isNotEmpty() }?.let { tables ->
                            { MonitorView(tables, monitorMap, onChoose = { monitorMap = it }, state.monitorOutcomes, writeTarget, onWrite = { confirmMonitor = it }) }
                        }
                    )
                }
            )
        }

        WriteToBinarySection(
            binLoaded = state.binLoaded,
            binFileName = state.binFileName,
            kfmiopMapConfigured = state.kfmiopMapConfigured,
            kfmiopMapName = state.kfmiopMapName,
            canWrite = state.canWrite,
            writeTarget = writeTarget,
            writeStatus = writeStatus,
            writeRefusal = state.writeRefusal,
            atMaximumNotice = state.atMaximumNotice,
            onWriteClick = { vm.requestWrite(writeTarget) },
            mapLabel = state.mapLabel,
            isScalar = state.isScalar
        )
    }
}

@Composable
private fun MdnormAndPlsolCard(
    state: KfmiopUiState,
    onTargetMdnormChange: (String) -> Unit,
    onAutoFitMdnorm: () -> Unit,
    onSetMed17PlsolModel: (Boolean) -> Unit,
    onApplyLogPlsol: () -> Unit,
    onFitLogBoost: () -> Unit
) {
    Surface(
        shape = MaterialTheme.shapes.small,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth().testTag("kfmiop-mdnorm-card")
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val mdnormPair = state.mdnormPair
            val currentMdnormNm = state.currentMdnormNm
            if (mdnormPair != null && currentMdnormNm != null) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "MDNORM Torque Normalization (${mdnormPair.first.tableName})",
                            style = MaterialTheme.typography.labelLarge
                        )
                        Text(
                            "Current BIN: ${"%.0f".format(Locale.ROOT, currentMdnormNm)} Nm" +
                                if (state.mdnormChanged) {
                                    " → Target: ${"%.0f".format(Locale.ROOT, state.targetMdnormNm)} Nm " +
                                        "(KFMIOP Z × ${"%.3f".format(Locale.ROOT, state.mdnormScale)}, written atomically)"
                                } else {
                                    " · Unchanged (scale 1.000)"
                                },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("kfmiop-mdnorm-status")
                        )
                    }
                    OutlinedTextField(
                        value = state.targetMdnormText,
                        onValueChange = onTargetMdnormChange,
                        label = { Text("Target MDNORM (Nm)") },
                        singleLine = true,
                        modifier = Modifier.width(175.dp).testTag("kfmiop-target-mdnorm")
                    )
                    if (state.needsHigherMdnorm && state.recommendedMdnormNm > currentMdnormNm + 0.5) {
                        Button(
                            onClick = onAutoFitMdnorm,
                            modifier = Modifier.testTag("kfmiop-mdnorm-autofit")
                        ) {
                            Text("Auto-fit (${state.recommendedMdnormNm.toLong()} Nm)")
                        }
                    }
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Pressure model:",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FilterChip(
                    selected = !state.useMed17PlsolModel,
                    onClick = { onSetMed17PlsolModel(false) },
                    label = { Text("Standard (KFURL 0.106)") },
                    modifier = Modifier.testTag("kfmiop-model-standard")
                )
                FilterChip(
                    selected = state.useMed17PlsolModel,
                    onClick = { onSetMed17PlsolModel(true) },
                    label = {
                        Text(
                            "MED17 PLSOL (fupsrls=%.4f, pbrints=%.0f)".format(
                                Locale.ROOT, state.med17Fupsrls, state.med17Pbrints
                            )
                        )
                    },
                    modifier = Modifier.testTag("kfmiop-med17-plsol-toggle")
                )
            }
            state.loggedEnvelope?.let { env ->
                val ceilingNote = buildString {
                    if (env.exceedsCurrentLoadCeiling) append(" · EXCEEDS BIN LOAD CEILING")
                    if (env.exceedsCurrentRpmCeiling) append(" · EXCEEDS BIN RPM CEILING")
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        String.format(
                            Locale.ROOT,
                            "Logged WOT (%d pts): peak %.1f%% load · %.0f mbar abs · %.0f RPM%s",
                            env.wotSampleCount, env.peakLoadPercent, env.peakBoostMbarAbs, env.peakRpm, ceilingNote
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (env.exceedsCurrentLoadCeiling || env.exceedsCurrentRpmCeiling) {
                            MaterialTheme.colorScheme.error
                        } else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f).testTag("kfmiop-log-envelope-summary")
                    )
                    env.meanFupsrls?.let { logFupsrls ->
                        OutlinedButton(
                            onClick = onApplyLogPlsol,
                            modifier = Modifier.testTag("kfmiop-apply-log-plsol")
                        ) {
                            Text("Use Log fupsrls (%.4f)".format(Locale.ROOT, logFupsrls))
                        }
                    }
                    if (env.exceedsCurrentLoadCeiling && env.peakBoostMbarAbs > 1500.0) {
                        val suggestedBoostMbar = (ceil((env.peakBoostMbarAbs * 1.05) / 100.0) * 100.0).toInt()
                        OutlinedButton(
                            onClick = onFitLogBoost,
                            modifier = Modifier.testTag("kfmiop-fit-log-boost")
                        ) {
                            Text("Fit Boost ($suggestedBoostMbar mbar)")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ScalarConfigurationCard(
    currentValue: Double,
    editedValue: String,
    onEditedValueChange: (String) -> Unit,
    boostPressureInput: String,
    onBoostPressureInputChange: (String) -> Unit,
    suggestedLoad: Double?,
    onApplySuggestedLoad: () -> Unit,
    usesAdaptiveVeModel: Boolean,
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

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Current Value",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    ParameterField(
                        value = String.format(Locale.ROOT, "%.2f", currentValue),
                        onValueChange = {},
                        label = "%",
                        tooltip = "Current max load ceiling from the BIN (read-only).",
                        readOnly = true,
                        textStyle = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.width(180.dp)
                    )
                }

                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                    contentDescription = "transforms to",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp)
                )

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Target Value",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    ParameterField(
                        value = editedValue,
                        onValueChange = onEditedValueChange,
                        label = "%",
                        tooltip = "Target max load ceiling. DS1 OTS is typically ~400%. " +
                            "High-power builds may need 450-470%.",
                        readOnly = false,
                        textStyle = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.width(180.dp)
                    )
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

            Text(
                text = "Boost \u2192 Load Helper",
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(bottom = 4.dp)
            )
            Text(
                text = if (usesAdaptiveVeModel)
                    "Enter desired manifold pressure to calculate the load ceiling using MED17 psrs_w (rlsol = (psrs − pbrints_w) × fupsrls_w)."
                else
                    "Enter desired manifold pressure to calculate the corresponding load ceiling.",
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
                    onValueChange = onBoostPressureInputChange,
                    label = "Boost (mbar abs)",
                    tooltip = "Target manifold absolute pressure in mbar (e.g. 3500 for ~2.5 bar boost).",
                    readOnly = false,
                    textStyle = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.width(180.dp)
                )

                if (suggestedLoad != null) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                        contentDescription = "yields",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp)
                    )
                    Text(
                        text = "\u2248 ${String.format(Locale.ROOT, "%.1f", suggestedLoad)}%",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    TextButton(onClick = onApplySuggestedLoad) {
                        Text("Apply")
                    }
                }
            }
        }
    }
}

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
    onApplySyncYAxis: (Array<Double>) -> Unit = {},
    hack5120: Boolean = false
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "$mapLabel Calculator",
                    style = MaterialTheme.typography.titleMedium
                )
                if (hack5120) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = MaterialTheme.shapes.extraSmall,
                        modifier = Modifier.testTag("kfmiop-5120-badge")
                    ) {
                        Text(
                            text = "5120 Mode (2× pressure)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                PressureColumn(
                    title = "Current (Analyzed)",
                    titleColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    mapPressure = KfmiopUiMapper.analyzedPressureText(analyzedMaxMapPressure),
                    boostPressure = KfmiopUiMapper.analyzedPressureText(analyzedMaxBoostPressure),
                    editable = false,
                    onMapPressureChange = {},
                    onBoostPressureChange = {},
                    modifier = Modifier.weight(1f),
                    testTagPrefix = "kfmiop-current"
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

            if (syncYAxis != null && syncYAxis.isNotEmpty() &&
                editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty() &&
                !syncYAxis.contentEquals(editedYAxis[0])
            ) {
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
                modifier = Modifier.width(130.dp)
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
                modifier = Modifier.width(130.dp)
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
    finalOutputBoost: Map3d?,
    currentPeakBoost: List<Pair<Double, Double>>,
    targetPeakBoost: List<Pair<Double, Double>>,
    monitor: (@Composable () -> Unit)?
) {
    var boostUnit by remember { mutableStateOf(BoostUnit.PSI) }
    // The monitor's tab goes when another definition has none of its maps.
    val shown = if (selectedTab == MONITOR_TAB && monitor == null) 0 else selectedTab

    Column(modifier = modifier) {
        PrimaryTabRow(selectedTabIndex = shown) {
            Tab(
                selected = shown == 0,
                onClick = { onTabSelected(0) },
                text = { Text("Torque") }
            )
            Tab(
                selected = shown == 1,
                onClick = { onTabSelected(1) },
                text = { Text("Boost") }
            )
            Tab(
                selected = shown == 2,
                onClick = { onTabSelected(2) },
                text = { Text("Boost Comparison") }
            )
            if (monitor != null) Tab(
                selected = shown == MONITOR_TAB,
                onClick = { onTabSelected(MONITOR_TAB) },
                text = { Text("Torque Monitor") }
            )
        }

        when (shown) {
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
                    outputMap = (finalOutputBoost ?: kfmiopResult?.outputBoost)?.let { boostUnit.convertMap(it) },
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
            MONITOR_TAB -> monitor?.invoke()
        }
    }
}

private const val MONITOR_TAB = 3

@Composable
private fun MonitorWarning(off: List<MonitorTable>, onShow: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth().testTag("kfmiop-monitor-warning")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.onErrorContainer, modifier = Modifier.size(18.dp))
            Text(
                "The torque monitor doesn't match this file: ${off.joinToString { it.map.name }}.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f).testTag("kfmiop-monitor-warning-text")
            )
            TextButton(onClick = onShow, modifier = Modifier.testTag("kfmiop-monitor-show")) { Text("Show") }
        }
    }
}

/** The monitoring maps, one at a time: the file's values beside the ones that fit, and a button for each. */
@Composable
private fun MonitorView(
    tables: List<MonitorTable>, chosen: MonitorMap?, onChoose: (MonitorMap) -> Unit,
    outcomes: Map<MonitorMap, BinWriteOutcome>, writeTarget: WriteTarget, onWrite: (MonitorTable) -> Unit
) {
    val table = tables.firstOrNull { it.map == chosen } ?: tables.firstOrNull { it.changedCells > 0 } ?: tables.first()
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically
        ) {
            TqSegmented(
                options = tables.map { it.map }, selected = table.map, onSelect = onChoose,
                label = { it.name }, optionTag = { "kfmiop-monitor-${it.name}" }
            )
            Spacer(Modifier.weight(1f))
            TqOutlineButton(
                writeTarget.writeLabel(table.map.name), onClick = { onWrite(table) },
                enabled = table.changedCells > 0 && writeTarget.isWritable, modifier = Modifier.testTag("kfmiop-monitor-write")
            )
        }
        Text(
            table.note ?: "${table.map.name} fits.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("kfmiop-monitor-note")
        )
        for (map in MonitorMap.entries) BoundedWriteStatusLine(
            status = outcomes[map].toWriteStatus(), modifier = Modifier.testTag("kfmiop-monitor-status-${map.name}"), successText = "${map.name} written"
        )
        SideBySideTables(
            inputLabel = "${table.map.name} (Current)", inputMap = table.current,
            outputLabel = "${table.map.name} (Proposed)", outputMap = table.proposed,
            modifier = Modifier.fillMaxWidth().weight(1f), tag = "kfmiop-monitor"
        )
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
    modifier: Modifier = Modifier,
    tag: String = "kfmiop"
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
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
                        testTagPrefix = "$tag-input"
                    )
                }
            } else {
                Text("No map loaded", style = MaterialTheme.typography.bodyMedium)
            }
        }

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
                        testTagPrefix = "$tag-output"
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
    writeRefusal: String?,
    atMaximumNotice: String?,
    onWriteClick: () -> Unit,
    mapLabel: String = "KFMIOP",
    isScalar: Boolean = false
) {
    val writeButtonText = writeTarget.writeLabel(if (isScalar) "Max Load Ceiling" else mapLabel)
    val refused = writeRefusal != null
    val primaryStatus = when {
        writeStatus != BinWriteStatus.Idle -> writeStatus
        writeRefusal != null -> BinWriteStatus.Blocked(writeRefusal)
        else -> BinWriteStatus.Idle
    }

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
                    status = primaryStatus,
                    modifier = Modifier.testTag("kfmiop-write-status")
                )
            }

            if (writeStatus != BinWriteStatus.Idle && writeRefusal != null) {
                Spacer(modifier = Modifier.height(8.dp))
                BoundedWriteStatusLine(
                    status = BinWriteStatus.Blocked(writeRefusal),
                    modifier = Modifier.testTag("kfmiop-write-refusal-note")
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
