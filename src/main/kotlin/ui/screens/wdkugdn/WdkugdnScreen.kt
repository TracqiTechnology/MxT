package ui.screens.wdkugdn

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import di.rememberWdkugdnViewModel
import domain.math.map.Map3d
import domain.model.alphan.AlphaNDiagnostic
import domain.model.optimizer.KfurlSelection
import domain.model.wdkugdn.WdkugdnCam
import domain.model.wdkugdn.WdkugdnInputs
import domain.model.wdkugdn.WdkugdnSetup
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.MapTable
import ui.components.WriteStatusLine
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.writeLabel
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogs
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.TqTheme
import java.util.Locale

private fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

/**
 * WDKUGDN throttle choke-angle & Alpha-N VE diagnostics screen.
 *
 * Pure declarative Compose view backed by [WdkugdnViewModel] (injected via Koin `CarScope`
 * or supplied explicitly in fake-backed tests). Contains zero direct imports of `BinParser`,
 * `BinWriter`, `WdkugdnLogParser`, `AlphaNLogParser`, `data.preferences.*`, `ProfileManager`,
 * or `CurrentProject`.
 */
@Composable
fun WdkugdnScreen(viewModel: WdkugdnViewModel? = null) {
    val vm = viewModel ?: rememberWdkugdnViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()
    val toolLogs = rememberToolLogs(LogTool.WDKUGDN)

    LaunchedEffect(toolLogs?.signature) {
        val logs = toolLogs
        vm.onToolLogsChanged(
            signature = logs?.signature,
            files = logs?.files.orEmpty(),
            label = logs?.label,
            hasLogs = logs != null && logs.logs.isNotEmpty()
        )
    }

    LaunchedEffect(state.wdkugdnWriteOutcome) {
        if (state.wdkugdnWriteOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearWdkugdnSuccessOutcome()
        }
    }
    LaunchedEffect(state.kfurlWriteOutcome) {
        if (state.kfurlWriteOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearKfurlSuccessOutcome()
        }
    }
    LaunchedEffect(state.kfpbrkWriteOutcome) {
        if (state.kfpbrkWriteOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearKfpbrkSuccessOutcome()
        }
    }

    state.pendingWrite?.let { pending ->
        AlertDialog(
            onDismissRequest = { vm.dismissWrite() },
            title = { Text(pending.title) },
            text = { Text(pending.message) },
            confirmButton = {
                TextButton(onClick = { vm.confirmWrite() }) {
                    Text("Yes")
                }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissWrite() }) {
                    Text("No")
                }
            }
        )
    }

    Column(modifier = Modifier.fillMaxSize()) {
        PrimaryTabRow(selectedTabIndex = state.selectedTab) {
            Tab(
                selected = state.selectedTab == 0,
                onClick = { vm.selectTab(0) },
                text = { Text("WDKUGDN") }
            )
            Tab(
                selected = state.selectedTab == 1,
                onClick = { vm.selectTab(1) },
                text = { Text("Alpha-N Diagnostic") }
            )
        }

        when (state.selectedTab) {
            0 -> WdkugdnTab(
                state = state,
                writeTarget = writeTarget,
                onSelectKfurl = { vm.selectKfurl(it) },
                onSelectKfprg = { vm.selectKfprg(it) },
                onWriteClick = { vm.requestWdkugdnWrite(writeTarget) }
            )
            1 -> AlphaNDiagnosticTab(
                state = state,
                toolLogs = toolLogs,
                writeTarget = writeTarget,
                onWriteKfurlClick = { vm.requestKfurlWrite(writeTarget) },
                onWriteKfpbrkClick = { vm.requestKfpbrkWrite(writeTarget) }
            )
        }
    }
}

// ── Tab 1: WDKUGDN ───────────────────────────────────────────────────

private fun trimmed(v: Double): String = String.format(Locale.ROOT, "%.1f", v)

@Composable
private fun WdkugdnTab(
    state: WdkugdnUiState,
    writeTarget: WriteTarget,
    onSelectKfurl: (TableDefinition) -> Unit,
    onSelectKfprg: (TableDefinition) -> Unit,
    onWriteClick: () -> Unit
) {
    val muted = TqTheme.colors.text2
    val setup = state.setup
    val pickNeeded = setup.kfurlNeedsChoice || setup.kfprgNeedsChoice
    val outputMap = state.outputMap
    val refusal = state.refusal

    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "WDKUGDN (Output)",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(bottom = 4.dp)
            )

            if (state.wdkugdnConfigured && state.kfwdkmsnConfigured && setup.kfurlNeedsChoice) {
                TablePicker("KFURL", "kfurl", setup.kfurlCandidates.map { it.first }, onSelectKfurl)
            }
            if (state.wdkugdnConfigured && state.kfwdkmsnConfigured && setup.kfprgNeedsChoice) {
                TablePicker("KFPRG", "kfprg", setup.kfprgCandidates.map { it.first }, onSelectKfprg)
            }
            if (refusal != null) {
                Text(
                    text = "Not calculated: $refusal",
                    style = MaterialTheme.typography.bodySmall,
                    color = TqTheme.colors.coral,
                    modifier = Modifier.testTag("wdkugdn-refusal")
                )
            }

            if (outputMap != null && outputMap.zAxis.isNotEmpty()) {
                Box(modifier = Modifier.fillMaxWidth().height(110.dp)) {
                    MapTable(map = outputMap, editable = false, testTagPrefix = "wdkugdn-output")
                }
                val refPvdk = setup.referencePvdkHpa(state.hack5120)
                val firstCamRow = setup.kfurl.table?.second?.yAxis?.firstOrNull()
                CamRow(
                    breakpoints = state.breakpoints,
                    used = state.camUsed,
                    cam = state.cam,
                    noLogs = state.noLogs,
                    loading = state.logsLoading,
                    muted = muted,
                    firstCamRow = firstCamRow
                )
                state.excludedLogsNote?.let { note ->
                    Text(
                        text = note,
                        style = MaterialTheme.typography.bodySmall,
                        color = muted,
                        modifier = Modifier.testTag("wdkugdn-excluded-logs")
                    )
                }
                val pvdkLabel = if (refPvdk < 700.0) "${trimmed(refPvdk)} hPa (5120-hack)" else "1013 hPa"
                Text(
                    text = "pspvdk 0.95, pvdk $pvdkLabel, 0 °C (FR BGMSZS / FUEDK)",
                    style = MaterialTheme.typography.bodySmall,
                    color = muted,
                    modifier = Modifier.testTag("wdkugdn-reference")
                )
                setup.klafUse?.let {
                    Text(it.text, style = MaterialTheme.typography.bodySmall, color = muted, modifier = Modifier.testTag("wdkugdn-klaf-source"))
                }
            } else if (!pickNeeded) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    tonalElevation = 1.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.padding(24.dp)
                    ) {
                        Text(
                            text = "No data available. Ensure WDKUGDN and KFWDKMSN map definitions are configured.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(8.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                val kumsrl = setup.kumsrl
                Text(
                    text = when (kumsrl) {
                        is WdkugdnInputs.Kumsrl.Found ->
                            "KUMSRL ${String.format(Locale.ROOT, "%.6f", kumsrl.value)} (${kumsrl.definition.zAxis.unit}), read from the BIN: " +
                                "implies ${WdkugdnInputs.litres(kumsrl.litres)} L"
                        is WdkugdnInputs.Kumsrl.Refused -> "KUMSRL: ${kumsrl.reason}"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("wdkugdn-kumsrl")
                )

                HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

                PrerequisiteRow(
                    label = "WDKUGDN map",
                    detail = if (state.wdkugdnConfigured) state.definitionTitle ?: "Configured" else "Not configured",
                    met = state.wdkugdnConfigured
                )

                PrerequisiteRow(
                    label = "KFWDKMSN map",
                    detail = if (state.kfwdkmsnConfigured) "Configured" else "Not configured",
                    met = state.kfwdkmsnConfigured
                )

                PrerequisiteRow(
                    label = "KFURL / KFPRG",
                    detail = when {
                        setup.kfurl is KfurlSelection.NoneDefined || setup.kfprg is KfurlSelection.NoneDefined -> "Not defined"
                        pickNeeded -> "Choose one of each pair above"
                        else -> "Configured"
                    },
                    met = !pickNeeded && setup.kfurl !is KfurlSelection.NoneDefined && setup.kfprg !is KfurlSelection.NoneDefined
                )

                PrerequisiteRow(
                    label = "BIN file",
                    detail = if (state.binLoaded) state.binFileName else "Not loaded",
                    met = state.binLoaded
                )

                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = onWriteClick,
                        enabled = state.binLoaded && state.wdkugdnConfigured && state.kfwdkmsnConfigured &&
                            state.canWriteWdkugdn && writeTarget.isWritable
                    ) {
                        Text(writeTarget.writeLabel("WDKUGDN"))
                    }

                    Spacer(modifier = Modifier.width(12.dp))

                    WriteStatusLine(
                        status = state.wdkugdnWriteOutcome.toWriteStatus(),
                        modifier = Modifier.testTag("wdkugdn-write-status")
                    )
                }
                WriteTargetNote(writeTarget)

                if (!state.wdkugdnConfigured || !state.kfwdkmsnConfigured) {
                    Text(
                        text = "Configure the WDKUGDN and KFWDKMSN map definitions in Setup.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
                if (state.logsLoading) {
                    Text(
                        text = "Reading the logs for the cam angle: Write is available once they are read.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp).testTag("wdkugdn-logs-loading")
                    )
                }
            }
        }
    }
}

@Composable
private fun CamRow(
    breakpoints: List<Double>,
    used: List<Double>?,
    cam: WdkugdnCam.Result,
    noLogs: Boolean,
    loading: Boolean,
    muted: Color,
    firstCamRow: Double? = null,
) {
    Text(
        text = if (noLogs) "cam: first cam row; no log of this car to read ${cam.column} from"
        else "cam: ${cam.column} (°KW, mean of the WOT samples, wdkba ≥ ${WdkugdnCam.WOT_MIN_THROTTLE.toInt()})",
        style = MaterialTheme.typography.bodySmall,
        color = muted,
        modifier = Modifier.testTag("wdkugdn-cam")
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        breakpoints.forEachIndexed { i, rpm ->
            val angle = used?.getOrNull(i)
            Text(
                text = "${rpm.toInt()}: ${if (angle == null) "-" else trimmed(angle)}",
                style = MaterialTheme.typography.labelSmall,
                color = if (cam.angles.getOrNull(i) == null) TqTheme.colors.text3 else TqTheme.colors.text,
                modifier = Modifier.testTag("wdkugdn-cam-$i")
            )
        }
    }
    val uncovered = cam.uncovered
    if (uncovered.isNotEmpty() && !loading) {
        val first = (firstCamRow ?: used?.firstOrNull())?.let { trimmed(it) } ?: "-"
        val rpms = uncovered.joinToString(", ") { breakpoints[it].toInt().toString() }
        Text(
            text = if (noLogs) "No log of this car to read ${cam.column} from: first cam row ($first °KW) used at $rpms rpm"
            else "No WOT sample with ${cam.column} at $rpms rpm: first cam row ($first °KW) used",
            style = MaterialTheme.typography.bodySmall,
            color = TqTheme.colors.warn,
            modifier = Modifier.testTag("wdkugdn-cam-fallback")
        )
    }
}

@Composable
private fun TablePicker(
    name: String,
    tag: String,
    candidates: List<TableDefinition>,
    onPick: (TableDefinition) -> Unit
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth().testTag("wdkugdn-$tag-picker")
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                "The definitions hold $name ${candidates.size} times. Choose the one this car uses; WDKUGDN is not calculated until you do.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            candidates.forEachIndexed { i, def ->
                TextButton(onClick = { onPick(def) }, modifier = Modifier.testTag("wdkugdn-$tag-option-$i")) {
                    Text(WdkugdnInputs.describe(def), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

// ── Tab 2: Alpha-N Diagnostic ─────────────────────────────────────────

@Composable
private fun AlphaNDiagnosticTab(
    state: WdkugdnUiState,
    toolLogs: ToolLogs?,
    writeTarget: WriteTarget,
    onWriteKfurlClick: () -> Unit,
    onWriteKfpbrkClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "Alpha-N Diagnostic",
                    style = MaterialTheme.typography.titleSmall
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Compares MAF-measured airflow (mshfm_w) against the throttle model estimate (msdk_w) " +
                        "to assess how well the car will run with the MAF unplugged (alpha-n / speed-density mode). " +
                        "Log both mshfm_w and msdk_w simultaneously across various RPM and load conditions.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.Top) {
                    Icon(
                        Icons.Filled.Info,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(14.dp).padding(top = 1.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "Also log pvdks_w and pus_w to enable VE model suggestions (KFURL, KFPRG, KFPBRK).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.Top) {
                    Icon(
                        Icons.Filled.Warning,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(14.dp).padding(top = 1.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "WDKUGDN defines the throttle body choke point — do NOT adjust it to fix alpha-n " +
                            "accuracy. See the Alpha-N Calibration Guide for the correct approach.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            toolLogs?.let { ToolLogsBar(it, modifier = Modifier.weight(1f)) }

            if (state.alphaNLoading) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp))
            }
        }

        if (state.alphaNLoadedLabel != null && state.alphaNResult == null && !state.alphaNLoading) {
            Text(
                text = "Could not analyze: log must contain nmot, mshfm_w, and msdk_w columns.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }

        state.alphaNResult?.let { result ->
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val (severityIcon, severityColor) = when (result.severity) {
                            AlphaNDiagnostic.Severity.GOOD ->
                                Icons.Filled.CheckCircle to MaterialTheme.colorScheme.tertiary
                            AlphaNDiagnostic.Severity.WARNING ->
                                Icons.Filled.Warning to MaterialTheme.colorScheme.primary
                            AlphaNDiagnostic.Severity.CRITICAL ->
                                Icons.Filled.Cancel to MaterialTheme.colorScheme.error
                        }
                        Icon(
                            imageVector = severityIcon,
                            contentDescription = result.severity.name,
                            tint = severityColor,
                            modifier = Modifier.size(32.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = "Alpha-N Readiness: ${result.severity.name}",
                                style = MaterialTheme.typography.titleMedium,
                                color = severityColor
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "Error type: ${result.errorType.name}  •  Pressure data: ",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Icon(
                                    imageVector = if (result.hasPressureData) Icons.Filled.CheckCircle
                                    else Icons.Filled.Cancel,
                                    contentDescription = null,
                                    tint = if (result.hasPressureData) TqTheme.colors.ok
                                    else TqTheme.colors.bad,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        StatItem("Samples", result.totalSamples.toString())
                        StatItem("Avg Error", String.format(Locale.ROOT, "%.1f%%", result.avgErrorPercent))
                        StatItem("RMS Error", String.format(Locale.ROOT, "%.1f%%", result.rmsErrorPercent))
                        StatItem("Max Error", String.format(Locale.ROOT, "%.1f%%", result.maxErrorPercent))
                    }

                    result.estimatedMultiplicativeCorrection?.let { mult ->
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Estimated multiplicative correction: ${String.format(Locale.ROOT, "%.3f", mult)} " +
                                "(${String.format(Locale.ROOT, "%+.1f%%", (mult - 1.0) * 100)})",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    if (result.estimatedAdditiveCorrection != null) {
                        Text(
                            text = "Estimated additive correction: ${String.format(Locale.ROOT, "%.1f", result.estimatedAdditiveCorrection)} kg/h",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            if (result.rpmBins.isNotEmpty()) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    tonalElevation = 1.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(text = "Per-RPM Breakdown", style = MaterialTheme.typography.titleSmall)
                        Spacer(modifier = Modifier.height(8.dp))

                        Row(modifier = Modifier.fillMaxWidth()) {
                            TableHeader("RPM", Modifier.weight(1f))
                            TableHeader("Samples", Modifier.weight(1f))
                            TableHeader("Avg mshfm", Modifier.weight(1f))
                            TableHeader("Avg msdk", Modifier.weight(1f))
                            TableHeader("Error %", Modifier.weight(1f))
                            TableHeader("RMS %", Modifier.weight(1f))
                        }
                        HorizontalDivider()

                        for (bin in result.rpmBins) {
                            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                                TableCell(bin.rpmCenter.toInt().toString(), Modifier.weight(1f))
                                TableCell(bin.sampleCount.toString(), Modifier.weight(1f))
                                TableCell(String.format(Locale.ROOT, "%.0f", bin.avgMshfm), Modifier.weight(1f))
                                TableCell(String.format(Locale.ROOT, "%.0f", bin.avgMsdk), Modifier.weight(1f))
                                TableCell(
                                    String.format(Locale.ROOT, "%+.1f", bin.avgErrorPercent),
                                    Modifier.weight(1f),
                                    color = when {
                                        kotlin.math.abs(bin.avgErrorPercent) <= 5.0 -> MaterialTheme.colorScheme.tertiary
                                        kotlin.math.abs(bin.avgErrorPercent) <= 15.0 -> MaterialTheme.colorScheme.primary
                                        else -> MaterialTheme.colorScheme.error
                                    }
                                )
                                TableCell(
                                    String.format(Locale.ROOT, "%.1f", bin.rmsErrorPercent),
                                    Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
            }

            result.suggestedKfurlMap?.let { suggestedKfurlMap ->
                result.kfurlSuggestion?.let { suggestion ->
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        tonalElevation = 2.dp,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(text = "KFURL — VE Slope (Suggested Correction)", style = MaterialTheme.typography.titleSmall)
                            Spacer(modifier = Modifier.height(8.dp))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceEvenly
                            ) {
                                StatItem("Current RMSE", String.format(Locale.ROOT, "%.2f%%", suggestion.currentRmse))
                                StatItem("Suggested RMSE", String.format(Locale.ROOT, "%.2f%%", suggestion.suggestedRmse))
                                StatItem("Reduction", String.format(Locale.ROOT, "%.1f%%", suggestion.errorReductionPercent))
                            }

                            result.currentKfurlMap?.let { inputMap ->
                                if (inputMap.zAxis.isNotEmpty()) {
                                    Spacer(modifier = Modifier.height(12.dp))
                                    Text(
                                        text = "KFURL (Current)",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Box(modifier = Modifier.fillMaxWidth().heightIn(max = 200.dp)) {
                                        MapTable(map = inputMap, editable = false)
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = "KFURL (Suggested)",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Box(modifier = Modifier.fillMaxWidth().heightIn(max = 200.dp)) {
                                MapTable(map = suggestedKfurlMap, editable = false)
                            }

                            Spacer(modifier = Modifier.height(12.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Button(
                                    onClick = onWriteKfurlClick,
                                    enabled = state.binLoaded && state.kfurlTableDef != null && writeTarget.isWritable
                                ) {
                                    Text(writeTarget.writeLabel("KFURL"))
                                }

                                Spacer(modifier = Modifier.width(12.dp))

                                WriteStatusLine(
                                    status = state.kfurlWriteOutcome.toWriteStatus(),
                                    modifier = Modifier.testTag("kfurl-write-status")
                                )
                            }
                            WriteTargetNote(writeTarget)

                            if (state.kfurlTableDef == null) {
                                Text(
                                    text = "KFURL not found in BIN/XDF. Ensure the binary contains a KFURL table definition.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(top = 4.dp)
                                )
                            }
                        }
                    }
                }
            }

            result.suggestedKfpbrkMap?.let { suggestedKfpbrkMap ->
                result.kfpbrkCorrections?.let { corrections ->
                    if (corrections.any { kotlin.math.abs(it.correctionFactor - 1.0) > 0.02 }) {
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            tonalElevation = 2.dp,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(16.dp)) {
                                Text(
                                    text = "KFPBRK — Combustion Chamber Correction (Suggested)",
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Spacer(modifier = Modifier.height(8.dp))

                                Row(modifier = Modifier.fillMaxWidth()) {
                                    TableHeader("RPM", Modifier.weight(1f))
                                    TableHeader("Factor", Modifier.weight(1f))
                                    TableHeader("Samples", Modifier.weight(1f))
                                    TableHeader("Confidence", Modifier.weight(1f))
                                }
                                HorizontalDivider()
                                for (c in corrections) {
                                    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
                                        TableCell(c.rpmCenter.toInt().toString(), Modifier.weight(1f))
                                        TableCell(
                                            "×${String.format(Locale.ROOT, "%.3f", c.correctionFactor)}",
                                            Modifier.weight(1f),
                                            color = when {
                                                kotlin.math.abs(c.correctionFactor - 1.0) <= 0.02 -> MaterialTheme.colorScheme.tertiary
                                                kotlin.math.abs(c.correctionFactor - 1.0) <= 0.05 -> MaterialTheme.colorScheme.primary
                                                else -> MaterialTheme.colorScheme.error
                                            }
                                        )
                                        TableCell(c.sampleCount.toString(), Modifier.weight(1f))
                                        TableCell(
                                            c.confidence.name,
                                            Modifier.weight(1f),
                                            color = when (c.confidence) {
                                                AlphaNDiagnostic.Confidence.HIGH -> MaterialTheme.colorScheme.tertiary
                                                AlphaNDiagnostic.Confidence.MEDIUM -> MaterialTheme.colorScheme.primary
                                                AlphaNDiagnostic.Confidence.LOW -> MaterialTheme.colorScheme.error
                                            }
                                        )
                                    }
                                }

                                result.currentKfpbrkMap?.let { inputMap ->
                                    if (inputMap.zAxis.isNotEmpty()) {
                                        Spacer(modifier = Modifier.height(12.dp))
                                        Text(
                                            text = "KFPBRK (Current)",
                                            style = MaterialTheme.typography.labelLarge,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Spacer(modifier = Modifier.height(4.dp))
                                        Box(modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp)) {
                                            MapTable(map = inputMap, editable = false)
                                        }
                                    }
                                }

                                Spacer(modifier = Modifier.height(12.dp))
                                Text(
                                    text = "KFPBRK (Suggested)",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Box(modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp)) {
                                    MapTable(map = suggestedKfpbrkMap, editable = false)
                                }

                                Spacer(modifier = Modifier.height(4.dp))
                                Row(verticalAlignment = Alignment.Top) {
                                    Icon(
                                        Icons.Filled.Warning,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(14.dp).padding(top = 1.dp)
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        text = "KFPBRK suggestions are preliminary — verify with Optimizer WOT logs for higher confidence.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }

                                Spacer(modifier = Modifier.height(12.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Button(
                                        onClick = onWriteKfpbrkClick,
                                        enabled = state.binLoaded && state.kfpbrkTableDef != null && writeTarget.isWritable
                                    ) {
                                        Text(writeTarget.writeLabel("KFPBRK"))
                                    }

                                    Spacer(modifier = Modifier.width(12.dp))

                                    WriteStatusLine(
                                        status = state.kfpbrkWriteOutcome.toWriteStatus(),
                                        modifier = Modifier.testTag("kfpbrk-write-status")
                                    )
                                }
                                WriteTargetNote(writeTarget)

                                if (state.kfpbrkTableDef == null) {
                                    Text(
                                        text = "KFPBRK not configured. Select the KFPBRK map in Setup.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.padding(top = 4.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            result.kfprgSuggestion?.let { kfprg ->
                if (kfprg.errorReductionPercent > 2.0) {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        tonalElevation = 2.dp,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(text = "KFPRG — Residual Gas Offset (Suggested)", style = MaterialTheme.typography.titleSmall)
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceEvenly
                            ) {
                                StatItem("Current RMSE", String.format(Locale.ROOT, "%.2f%%", kfprg.currentRmse))
                                StatItem("Suggested", String.format(Locale.ROOT, "%.0f hPa", kfprg.optimalKfprg))
                                StatItem("New RMSE", String.format(Locale.ROOT, "%.2f%%", kfprg.suggestedRmse))
                                StatItem("Reduction", String.format(Locale.ROOT, "%.1f%%", kfprg.errorReductionPercent))
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Row(verticalAlignment = Alignment.Top) {
                                Icon(
                                    Icons.Filled.Info,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.tertiary,
                                    modifier = Modifier.size(14.dp).padding(top = 1.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = "Part-throttle data improves KFPRG accuracy — residual gas dominates at low load.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.tertiary
                                )
                            }

                            kfprg.perRpmValues?.let { perRpm ->
                                if (perRpm.size >= 2) {
                                    val range = perRpm.maxOf { it.second } - perRpm.minOf { it.second }
                                    if (range > 5.0) {
                                        Spacer(modifier = Modifier.height(8.dp))
                                        Text(
                                            text = "Per-RPM KFPRG (varies by ${String.format(Locale.ROOT, "%.0f", range)} hPa):",
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                        Row(modifier = Modifier.fillMaxWidth()) {
                                            TableHeader("RPM", Modifier.weight(1f))
                                            TableHeader("KFPRG (hPa)", Modifier.weight(1f))
                                        }
                                        HorizontalDivider()
                                        for ((rpm, value) in perRpm) {
                                            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
                                                TableCell(rpm.toInt().toString(), Modifier.weight(1f))
                                                TableCell(String.format(Locale.ROOT, "%.0f", value), Modifier.weight(1f))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (result.recommendations.isNotEmpty()) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    tonalElevation = 1.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(text = "Recommendations", style = MaterialTheme.typography.titleSmall)
                        Spacer(modifier = Modifier.height(8.dp))
                        for (rec in result.recommendations) {
                            if (rec.isNotEmpty()) {
                                Text(
                                    text = rec,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.padding(vertical = 2.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatItem(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(text = value, style = MaterialTheme.typography.titleMedium)
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun TableHeader(text: String, modifier: Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(vertical = 4.dp)
    )
}

@Composable
private fun TableCell(
    text: String,
    modifier: Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface
) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = color,
        modifier = modifier.padding(vertical = 2.dp)
    )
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
            tint = if (met) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error,
            modifier = Modifier.size(16.dp)
        )

        Spacer(modifier = Modifier.width(8.dp))

        Text(
            text = "$label:",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.width(110.dp)
        )

        Text(
            text = detail,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
