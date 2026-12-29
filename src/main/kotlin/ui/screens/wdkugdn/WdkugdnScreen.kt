package ui.screens.wdkugdn

import androidx.compose.foundation.layout.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import di.rememberWdkugdnViewModel
import domain.math.map.Map3d
import domain.model.alphan.AlphaNDiagnostic
import domain.model.wdkugdn.WdkugdnCam
import domain.model.wdkugdn.WdkugdnInputs
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.MapTable
import ui.components.mapTableHeight
import ui.components.PageWithWriteBand
import ui.components.WriteBand
import ui.components.WriteStatusLine
import ui.components.rememberWriteTarget
import ui.components.tq.Plate
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqViewPills
import ui.navigation.CarSection
import ui.navigation.LocalNavigationState
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.MxtDimens
import ui.theme.TqTheme
import java.util.Locale
import kotlin.math.abs

private const val THROTTLE_PAIR = "KFMSNWDK · KFWDKMSN"

private fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

private fun trimmed(v: Double): String = String.format(Locale.ROOT, "%.1f", v)

/**
 * `Air Model -> Alpha-N`: WDKUGDN beside the file's own, the KFMSNWDK / KFWDKMSN pair read-only (MxT has no
 * calculator for it, so neither is written without its inverse), and the MAF vs throttle-model diagnostic of
 * the picked logs.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WdkugdnScreen(viewModel: WdkugdnViewModel? = null) {
    val vm = viewModel ?: rememberWdkugdnViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()
    val toolLogs = rememberToolLogs(LogTool.WDKUGDN)
    val nav = LocalNavigationState.current
    val openSetup = { nav?.openCarSection(CarSection.Setup); Unit }

    LaunchedEffect(toolLogs?.signature) {
        val logs = toolLogs
        vm.onToolLogsChanged(
            signature = logs?.signature,
            files = logs?.files.orEmpty(),
            label = logs?.label,
            hasLogs = logs != null && logs.logs.isNotEmpty()
        )
    }

    LaunchedEffect(state.writeOutcome) {
        if (state.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccessOutcome()
        }
    }

    PageWithWriteBand(
        modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 16.dp).testTag("alphan-screen"),
        band = { AlphaNBand(state, writeTarget, vm.canWriteWdkugdn(state)) { vm.requestWdkugdnWrite(writeTarget) } },
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            if (state.availableViews.isNotEmpty()) {
                TqViewPills(
                    views = state.availableViews,
                    selected = state.selectedView,
                    onSelect = vm::selectView,
                    label = { if (it == AlphaNView.WDKUGDN) state.wdkugdnLabel else it.name },
                    optionTag = { "alphan-view-${it.name.lowercase()}" },
                )
            }
            toolLogs?.let {
                Box(modifier = Modifier.widthIn(min = 260.dp, max = 560.dp)) { ToolLogsBar(it) }
            }
        }
        Spacer(Modifier.height(12.dp))

        if (state.wdkugdnPair != null && state.kfmsnwdkPair == null) {
            MissingMap(listOf("KFMSNWDK"), "alphan-kfmsnwdk", openSetup)
        }
        when {
            state.availableViews.isEmpty() -> MissingMap(listOf(state.wdkugdnLabel), "alphan", openSetup)
            state.selectedView == AlphaNView.WDKUGDN -> WdkugdnView(
                state = state,
                onSelectKfurl = vm::selectKfurl,
                onSelectKfprg = vm::selectKfprg,
                onOpenSetup = openSetup,
                ringed = { row, column -> vm.cellDiffersFromFile(state, row, column) },
            )
            state.selectedView == AlphaNView.KFMSNWDK ->
                ReadOnlyMap("KFMSNWDK", state.kfmsnwdkPair, "alphan-kfmsnwdk")
            else -> ReadOnlyMap("KFWDKMSN", state.kfwdkmsnPair, "alphan-kfwdkmsn")
        }

        AlphaNDiagnosticPlate(state)
    }

    state.pendingWrite?.let { pending ->
        AlertDialog(
            onDismissRequest = { vm.dismissWrite() },
            title = { Text(pending.title) },
            text = { Text(pending.message) },
            confirmButton = {
                TextButton(onClick = { vm.confirmWrite() }, modifier = Modifier.testTag("write-confirm-yes")) {
                    Text("Yes")
                }
            },
            dismissButton = { TextButton(onClick = { vm.dismissWrite() }) { Text("No") } },
        )
    }
}

@Composable
private fun AlphaNBand(state: WdkugdnUiState, writeTarget: WriteTarget, canWrite: Boolean, onWrite: () -> Unit) {
    val label = state.wdkugdnLabel
    if (state.availableViews.isNotEmpty() && state.selectedView != AlphaNView.WDKUGDN) {
        WriteBand(
            title = THROTTLE_PAIR,
            what = "KFMSNWDK + KFWDKMSN",
            target = writeTarget,
            onWrite = {},
            enabled = false,
            idle = true,
            reason = "Read-only — no KFMSNWDK / KFWDKMSN calculator",
            modifier = Modifier.testTag("alphan-write-band"),
        )
        return
    }
    val reason = when {
        !state.binLoaded -> "No BIN loaded"
        state.labelPair == null -> "$label is not in this definition"
        // The page names the missing maps; keep the write refused in the band.
        state.missingMaps.isNotEmpty() -> null
        state.wdkugdnPair == null -> "Read-only — no $label calculator"
        state.setup.kfurlNeedsChoice || state.setup.kfprgNeedsChoice -> "Choose KFURL and KFPRG"
        state.refusal != null -> "$label is not calculated"
        else -> null
    }
    WriteBand(
        title = label,
        what = label,
        target = writeTarget,
        onWrite = onWrite,
        enabled = canWrite,
        pending = state.logsLoading,
        writeRefused = state.missingMaps.isNotEmpty(),
        reason = reason,
        modifier = Modifier.testTag("alphan-write-band"),
        options = {
            if (state.logsLoading) {
                Text(
                    text = "Reading logs…",
                    style = TqTheme.typography.bodySmall,
                    color = TqTheme.colors.text2,
                    modifier = Modifier.testTag("wdkugdn-logs-loading"),
                )
            }
            WriteStatusLine(state.writeOutcome.toWriteStatus(), Modifier.testTag("wdkugdn-write-status"))
        },
    )
}

@Composable
private fun MissingMap(names: List<String>, tag: String, onOpenSetup: () -> Unit) {
    Plate(modifier = Modifier.fillMaxWidth().testTag("$tag-missing")) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (names.size == 1) "${names.single()} is not in this definition"
                else "${names.dropLast(1).joinToString(", ")} and ${names.last()} are not in this definition",
                style = TqTheme.typography.bodyMedium,
                color = TqTheme.colors.text2,
            )
            TqOutlineButton(
                text = "Open Setup",
                onClick = onOpenSetup,
                size = TqButtonSize.MEDIUM,
                modifier = Modifier.testTag("$tag-open-setup"),
            )
        }
    }
}

/** A table's height inside the scrolling page: the header, its rows up to a viewport of 420 dp, and the scrollbar. */
private fun tableHeight(map: Map3d) = mapTableHeight(map.zAxis.size.coerceAtLeast(1)) + 58.dp

@Composable
private fun ReadOnlyMap(name: String, pair: Pair<TableDefinition, Map3d>?, tag: String) {
    if (pair == null) return
    val (def, map) = pair
    Plate(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = if (def.zAxis.unit.isBlank()) name else "$name · ${def.zAxis.unit}",
            style = TqTheme.typography.titleMedium,
            color = TqTheme.colors.text,
        )
        Spacer(Modifier.height(10.dp))
        Box(modifier = Modifier.fillMaxWidth().height(tableHeight(map))) {
            MapTable(map = map, editable = false, testTagPrefix = tag)
        }
    }
}

@Composable
private fun WdkugdnView(
    state: WdkugdnUiState,
    onSelectKfurl: (TableDefinition) -> Unit,
    onSelectKfprg: (TableDefinition) -> Unit,
    onOpenSetup: () -> Unit,
    ringed: (Int, Int) -> Boolean,
) {
    val colors = TqTheme.colors
    val muted = colors.text2
    val setup = state.setup
    val original = state.labelPair?.second ?: return
    val calculable = state.wdkugdnPair != null && state.missingMaps.isEmpty()

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (calculable && setup.kfurlNeedsChoice) {
            TablePicker("KFURL", "kfurl", setup.kfurlCandidates.map { it.first }, onSelectKfurl)
        }
        if (calculable && setup.kfprgNeedsChoice) {
            TablePicker("KFPRG", "kfprg", setup.kfprgCandidates.map { it.first }, onSelectKfprg)
        }
        state.refusal?.takeIf { calculable }?.let { refusal ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                StatusDot(StatusKind.Bad, modifier = Modifier.padding(top = 5.dp))
                Text(
                    text = "Not calculated: $refusal",
                    style = TqTheme.typography.bodySmall,
                    color = colors.bad,
                    modifier = Modifier.testTag("wdkugdn-refusal"),
                )
            }
        }
        if (state.missingMaps.isNotEmpty()) {
            MissingMap(state.missingMaps, "wdkugdn-inputs", onOpenSetup)
        }

        Plate(modifier = Modifier.fillMaxWidth()) {
            if (calculable) {
                Row(
                    Modifier.fillMaxWidth().height(tableHeight(original)),
                    horizontalArrangement = Arrangement.spacedBy(MxtDimens.space3),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("${state.wdkugdnLabel} (Original)", style = TqTheme.typography.labelMedium, color = muted)
                        MapTable(map = original, editable = false, testTagPrefix = "wdkugdn-original")
                    }
                    Column(Modifier.weight(1f)) {
                        Text("${state.wdkugdnLabel} (Calculated)", style = TqTheme.typography.labelMedium)
                        state.outputMap?.let {
                            MapTable(map = it, editable = false, testTagPrefix = "wdkugdn-calculated", ringed = ringed)
                        }
                    }
                }
            } else {
                Text(
                    text = "${state.wdkugdnLabel} (Original)",
                    style = TqTheme.typography.labelMedium,
                    color = muted,
                )
                Spacer(Modifier.height(6.dp))
                Box(modifier = Modifier.fillMaxWidth().height(tableHeight(original))) {
                    MapTable(map = original, editable = false, testTagPrefix = "wdkugdn-original")
                }
            }
        }

        if (calculable && state.outputMap != null) {
            CamRow(
                breakpoints = state.breakpoints,
                used = state.camUsed,
                cam = state.cam,
                noLogs = state.noLogs,
                loading = state.logsLoading,
                muted = muted,
                firstCamRow = setup.kfurl.table?.second?.yAxis?.firstOrNull(),
            )
            state.excludedLogsNote?.let { note ->
                Text(note, style = TqTheme.typography.bodySmall, color = muted, modifier = Modifier.testTag("wdkugdn-excluded-logs"))
            }
            val refPvdk = setup.referencePvdkHpa(state.hack5120)
            val pvdkLabel = if (refPvdk < 700.0) "${trimmed(refPvdk)} hPa (5120-hack)" else "1013 hPa"
            Text(
                text = "pspvdk 0.95, pvdk $pvdkLabel, 0 °C (FR BGMSZS / FUEDK)",
                style = TqTheme.typography.bodySmall,
                color = muted,
                modifier = Modifier.testTag("wdkugdn-reference"),
            )
            setup.klafUse?.let {
                Text(it.text, style = TqTheme.typography.bodySmall, color = muted, modifier = Modifier.testTag("wdkugdn-klaf-source"))
            }
        }

        if (calculable) {
            Text(
                text = when (val kumsrl = setup.kumsrl) {
                    is WdkugdnInputs.Kumsrl.Found ->
                        "KUMSRL ${String.format(Locale.ROOT, "%.6f", kumsrl.value)} (${kumsrl.definition.zAxis.unit}), " +
                            "read from the BIN: implies ${WdkugdnInputs.litres(kumsrl.litres)} L"
                    is WdkugdnInputs.Kumsrl.Refused -> "KUMSRL: ${kumsrl.reason}"
                },
                style = TqTheme.typography.bodySmall,
                color = muted,
                modifier = Modifier.testTag("wdkugdn-kumsrl"),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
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
        style = TqTheme.typography.bodySmall,
        color = muted,
        modifier = Modifier.testTag("wdkugdn-cam")
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        breakpoints.forEachIndexed { i, rpm ->
            val angle = used?.getOrNull(i)
            Text(
                text = "${rpm.toInt()}: ${if (angle == null) "-" else trimmed(angle)}",
                style = TqTheme.typography.monoNumbers,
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
            style = TqTheme.typography.bodySmall,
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
    Plate(modifier = Modifier.fillMaxWidth().testTag("wdkugdn-$tag-picker")) {
        Text(
            text = "$name is defined ${candidates.size} times",
            style = TqTheme.typography.bodyMedium,
            color = TqTheme.colors.text,
        )
        Spacer(Modifier.height(8.dp))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            candidates.forEachIndexed { i, def ->
                TqOutlineButton(
                    text = WdkugdnInputs.describe(def),
                    onClick = { onPick(def) },
                    size = TqButtonSize.SMALL,
                    modifier = Modifier.testTag("wdkugdn-$tag-option-$i"),
                )
            }
        }
    }
}

// ── MAF vs throttle model ────────────────────────────────────────────

@Composable
private fun AlphaNDiagnosticPlate(state: WdkugdnUiState) {
    val colors = TqTheme.colors
    val result = state.alphaNResult
    val failed = state.alphaNLoadedLabel != null && result == null && !state.alphaNLoading
    val noLogs = state.alphaNLoadedLabel == null && !state.alphaNLoading
    if (result == null && !failed && !state.alphaNLoading && !noLogs) return

    Spacer(Modifier.height(12.dp))
    Plate(modifier = Modifier.fillMaxWidth().testTag("alphan-diagnostic")) {
        Text("MAF vs throttle model", style = TqTheme.typography.titleMedium, color = colors.text)
        Spacer(Modifier.height(10.dp))
        if (state.alphaNLoading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        if (noLogs) Text("No logs yet", style = TqTheme.typography.bodySmall, color = TqTheme.colors.text3)
        if (failed) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                StatusDot(StatusKind.Bad, modifier = Modifier.padding(top = 5.dp))
                Text(
                    text = "Could not analyze: log must contain nmot, mshfm_w, and msdk_w columns.",
                    style = TqTheme.typography.bodySmall,
                    color = colors.bad,
                )
            }
        }
        if (result != null && !state.alphaNLoading) DiagnosticResult(result)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DiagnosticResult(result: AlphaNDiagnostic.AlphaNResult) {
    val colors = TqTheme.colors
    val (kind, severity) = when (result.severity) {
        AlphaNDiagnostic.Severity.GOOD -> StatusKind.Ok to "Good"
        AlphaNDiagnostic.Severity.WARNING -> StatusKind.Warn to "Warning"
        AlphaNDiagnostic.Severity.CRITICAL -> StatusKind.Bad to "Critical"
    }
    val errorType = when (result.errorType) {
        AlphaNDiagnostic.ErrorType.ADDITIVE -> "Additive error"
        AlphaNDiagnostic.ErrorType.MULTIPLICATIVE -> "Multiplicative error"
        AlphaNDiagnostic.ErrorType.RPM_DEPENDENT -> "RPM-dependent error"
        AlphaNDiagnostic.ErrorType.MIXED -> "Mixed error"
        AlphaNDiagnostic.ErrorType.INSUFFICIENT_DATA -> "Too few samples"
    }
    Row(
        modifier = Modifier.testTag("alphan-diagnostic-result"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusDot(kind)
        Text("$severity · $errorType", style = TqTheme.typography.bodyMedium, color = colors.text)
    }
    Spacer(Modifier.height(10.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(28.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Stat("Samples", result.totalSamples.toString())
        Stat("Average error", String.format(Locale.ROOT, "%.1f %%", result.avgErrorPercent))
        Stat("RMS error", String.format(Locale.ROOT, "%.1f %%", result.rmsErrorPercent))
        Stat("Largest error", String.format(Locale.ROOT, "%.1f %%", result.maxErrorPercent))
        result.estimatedMultiplicativeCorrection?.let {
            Stat("Multiplicative correction", String.format(Locale.ROOT, "%.3f (%+.1f %%)", it, (it - 1.0) * 100))
        }
        result.estimatedAdditiveCorrection?.let {
            Stat("Additive correction", String.format(Locale.ROOT, "%.1f kg/h", it))
        }
    }
    if (result.rpmBins.isEmpty()) return

    Spacer(Modifier.height(14.dp))
    DiagnosticRow(listOf("rpm", "Samples", "mshfm_w", "msdk_w", "Error %", "RMS %"), colors.text3)
    for (bin in result.rpmBins) {
        DiagnosticRow(
            listOf(
                bin.rpmCenter.toInt().toString(),
                bin.sampleCount.toString(),
                String.format(Locale.ROOT, "%.0f", bin.avgMshfm),
                String.format(Locale.ROOT, "%.0f", bin.avgMsdk),
                String.format(Locale.ROOT, "%+.1f", bin.avgErrorPercent),
                String.format(Locale.ROOT, "%.1f", bin.rmsErrorPercent),
            ),
            color = when {
                abs(bin.avgErrorPercent) <= 5.0 -> colors.text
                abs(bin.avgErrorPercent) <= 15.0 -> colors.warn
                else -> colors.bad
            },
        )
    }
}

@Composable
private fun Stat(label: String, value: String) {
    Column {
        Text(label, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2)
        Text(value, style = TqTheme.typography.titleMedium, color = TqTheme.colors.text)
    }
}

@Composable
private fun DiagnosticRow(cells: List<String>, color: Color) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        cells.forEach { cell ->
            Text(
                text = cell,
                style = TqTheme.typography.monoNumbers,
                color = color,
                textAlign = TextAlign.End,
                modifier = Modifier.weight(1f),
            )
        }
    }
}
