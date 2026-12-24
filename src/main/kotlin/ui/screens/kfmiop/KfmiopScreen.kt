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
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.BoundedWriteStatusLine
import ui.components.ChartSeries
import ui.components.LabelledCheckbox
import ui.components.LineChart
import ui.components.MapAxis
import ui.components.MapPickerDialog
import ui.components.ParameterField
import ui.components.SettingsAndComparison
import ui.components.SharedAxisConfirmationText
import ui.components.SideBySideTables
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.writeLabel
import ui.screens.kfmirl.KfmirlActions
import ui.screens.kfmirl.KfmirlUiState
import ui.screens.kfmirl.KfmirlView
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

internal fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

/**
 * The torque model and its inverse on one page: KFMIOP / KFLMIOP rescaling, and the KFMIRL / KFLMIRL that follows it.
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
    var showKfmirlPicker by remember { mutableStateOf(false) }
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
    ClearWrittenMonitors(state.monitorOutcomes, vm::clearSuccessMonitorOutcome)

    // Dialogs
    if (showMapPicker) {
        MapPickerDialog(
            title = "Select ${state.mapLabel} Map",
            tableDefinitions = state.tableDefinitions,
            initialValue = state.kfmiopPair?.first,
            onSelected = { vm.selectKfmiopMap(it) },
            onDismiss = { showMapPicker = false },
            initialFilter = "KFMIOP"
        )
    }

    if (showKfmirlPicker) {
        MapPickerDialog(
            title = "Select ${state.kfmirl.label} Map",
            tableDefinitions = state.tableDefinitions,
            initialValue = state.kfmirl.pair?.first,
            onSelected = { vm.selectKfmirlMap(it) },
            onDismiss = { showKfmirlPicker = false },
            initialFilter = "KFMIRL"
        )
    }
    val kfmirlActions = KfmirlActions(
        onSelectMap = { showKfmirlPicker = true },
        onRpmAxisChanged = vm::updateKfmirlRpmAxis,
        onLoadsChanged = vm::updateKfmirlLoads,
        onReset = vm::resetKfmirlLoads,
        onTargetMaxLoadChange = vm::updateKfmirlTargetMaxLoad,
        onScaleLoadZValuesChange = vm::setKfmirlScaleLoadZValues
    )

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

            KfmirlView(state.kfmirl, kfmirlActions, Modifier.fillMaxWidth().weight(1f))
        } else {
            SettingsAndComparison(
                modifier = Modifier.weight(1f),
                // KFMIRL has its rpm axis and a row of controls above its tables.
                minComparisonHeight = if (selectedTab == KFMIRL_TAB) 520.dp else 380.dp,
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
                            keep = state.keepKfmiop,
                            onKeepChange = if (state.kfmirl.pair != null) vm::setKeepKfmiop else null,
                            kfmirlLabel = state.kfmirl.label,
                            syncYAxis = state.kfmirl.ownRpmAxis.takeUnless { state.keepKfmiop },
                            onApplySyncYAxis = { vm.applySyncYAxis(it) },
                            hack5120 = state.hack5120
                        )
                        if (state.supportsMdnormScaling && !state.keepKfmiop) {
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
                            MonitorWarning("kfmiop", off, onShow = {
                                monitorMap = off.first().map
                                selectedTab = MONITOR_TAB
                            })
                        }
                    }
                },
                comparison = {
                    ComparisonArea(
                        modifier = Modifier.fillMaxSize(),
                        mapLabel = state.mapLabel,
                        kfmirlLabel = state.kfmirl.label,
                        kfmirl = if (state.hasKfmirl) ({ KfmirlView(state.kfmirl, kfmirlActions, it) }) else null,
                        selectedTab = selectedTab,
                        onTabSelected = { selectedTab = it },
                        inputKfmiop = state.normalizedKfmiop,
                        kfmiopResult = state.kfmiopResult,
                        finalOutputKfmiop = state.finalOutputKfmiop,
                        finalOutputBoost = state.finalOutputBoost,
                        currentPeakBoost = state.currentPeakBoost,
                        targetPeakBoost = state.targetPeakBoost,
                        monitor = state.monitor.takeIf { it.isNotEmpty() }?.let { tables ->
                            { MonitorView("kfmiop", tables, monitorMap, onChoose = { monitorMap = it }, state.monitorOutcomes, writeTarget, onWrite = { vm.writeMonitor(it) }) }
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
            kfmirl = state.kfmirl.takeIf { state.hasKfmirl },
            writtenMaps = state.writtenMaps,
            canWrite = state.canWrite,
            writeTarget = writeTarget,
            writeStatus = writeStatus,
            writeRefusal = state.writeRefusal,
            atMaximumNotice = state.atMaximumNotice,
            onWriteClick = { vm.requestWrite(writeTarget) },
            mapLabel = state.mapLabel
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
    keep: Boolean = false,
    onKeepChange: ((Boolean) -> Unit)? = null,
    kfmirlLabel: String = "KFMIRL",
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
                Spacer(Modifier.weight(1f))
                if (onKeepChange != null) LabelledCheckbox("Keep $mapLabel as it is", keep, onKeepChange, Modifier.testTag("kfmiop-keep"))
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
                    editable = !keep,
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

            if (!keep && editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty()) {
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
                            text = "$kfmirlLabel RPM axis was edited.",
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
    mapLabel: String,
    kfmirlLabel: String,
    kfmirl: (@Composable (Modifier) -> Unit)?,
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
    // A tab goes when the car's family or definition has none of its maps.
    val tabs = listOfNotNull(
        KFMIOP_TAB to mapLabel,
        if (kfmirl != null) KFMIRL_TAB to kfmirlLabel else null,
        BOOST_TAB to "Boost",
        BOOST_COMPARISON_TAB to "Boost Comparison",
        if (monitor != null) MONITOR_TAB to "Torque Monitor" else null
    )
    val shown = if (tabs.any { it.first == selectedTab }) selectedTab else KFMIOP_TAB

    Column(modifier = modifier) {
        PrimaryTabRow(selectedTabIndex = tabs.indexOfFirst { it.first == shown }) {
            for ((tab, title) in tabs) Tab(selected = shown == tab, onClick = { onTabSelected(tab) }, text = { Text(title) })
        }

        when (shown) {
            KFMIRL_TAB -> kfmirl?.invoke(Modifier.fillMaxWidth().weight(1f))
            KFMIOP_TAB -> {
                if (finalOutputKfmiop != null) {
                    OutputAxisBanner(outputKfmiop = finalOutputKfmiop)
                }
                SideBySideTables(
                    inputLabel = "$mapLabel (Current)",
                    inputMap = inputKfmiop,
                    outputLabel = "$mapLabel (Rescaled)",
                    outputMap = finalOutputKfmiop,
                    modifier = Modifier.fillMaxWidth().weight(1f)
                )
            }
            BOOST_TAB -> {
                BoostUnitToggle(boostUnit) { boostUnit = it }
                SideBySideTables(
                    inputLabel = "Boost (Current) — ${boostUnit.label}",
                    inputMap = kfmiopResult?.inputBoost?.let { boostUnit.convertMap(it) },
                    outputLabel = "Boost (Rescaled) — ${boostUnit.label}",
                    outputMap = (finalOutputBoost ?: kfmiopResult?.outputBoost)?.let { boostUnit.convertMap(it) },
                    modifier = Modifier.fillMaxWidth().weight(1f)
                )
            }
            BOOST_COMPARISON_TAB -> {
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

private const val KFMIOP_TAB = 0
private const val KFMIRL_TAB = 1
private const val BOOST_TAB = 2
private const val BOOST_COMPARISON_TAB = 3
private const val MONITOR_TAB = 4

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
    kfmirl: KfmirlUiState?,
    writtenMaps: List<String>,
    canWrite: Boolean,
    writeTarget: WriteTarget,
    writeStatus: BinWriteStatus,
    writeRefusal: String?,
    atMaximumNotice: String?,
    onWriteClick: () -> Unit,
    mapLabel: String = "KFMIOP"
) {
    val writeButtonText = writeTarget.writeLabel(writtenMaps.ifEmpty { listOf(mapLabel) }.joinToString(" + "))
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
            if (kfmirl != null) PrerequisiteRow(
                label = "${kfmirl.label} map",
                detail = kfmirl.mapName ?: "Not configured",
                met = kfmirl.pair != null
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

            kfmirl?.leftOut?.let {
                BoundedWriteStatusLine(
                    status = BinWriteStatus.Blocked("${kfmirl.label} stays as it is: $it"),
                    modifier = Modifier.padding(top = 8.dp).testTag("kfmirl-left-out")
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
                    else -> "Select the $mapLabel map definition."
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
