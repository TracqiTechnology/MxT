package ui.screens.optimizer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.TrendingUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.parser.xdf.TableDefinition
import di.rememberOptimizerViewModel
import domain.math.map.Map3d
import domain.model.ldrpid.KfldimxAxisConflict
import domain.model.ldrpid.scaledKfldimx
import domain.model.optimizer.*
import domain.model.simulator.Me7Simulator
import domain.port.BinWriteOutcome
import ui.components.BinWriteStatus
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.LocalFileChooser
import ui.components.MapTable
import ui.components.ParameterField
import ui.components.PidGainOptimizationCard
import ui.components.WriteStatusLine
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqSegmented
import ui.components.writeLabel
import ui.navigation.currentEcuModule
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.TqTheme
import ui.theme.*
import java.io.File

@Composable
fun OptimizerScreen(initialTab: String? = null) {
    val vm = rememberOptimizerViewModel()
    val state by vm.uiState.collectAsState()
    val scrollState = rememberScrollState()

    val toolLogs = rememberToolLogs(LogTool.OPTIMIZER)
    val toolLogsInput = remember(toolLogs?.signature, toolLogs?.files, toolLogs?.label) {
        toolLogs?.let { OptimizerToolLogsInput(it.signature, it.files, it.label) }
    }
    LaunchedEffect(toolLogsInput) {
        vm.onToolLogsChanged(toolLogsInput)
    }

    var initialTabApplied by remember(initialTab) { mutableStateOf(false) }
    LaunchedEffect(initialTab, state.tabTitles, initialTabApplied) {
        if (!initialTabApplied && initialTab != null && initialTab in state.tabTitles) {
            vm.openTabByTitle(initialTab)
            initialTabApplied = true
        }
    }

    // A tab opens at its top, also when "Open map →" was clicked far down the Signal chain tab.
    LaunchedEffect(state.selectedTab) { scrollState.scrollTo(0) }

    val result = state.result
    val isAdaptiveVe = state.isAdaptiveVe
    val hasKfpbrk = state.hasKfpbrk

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(8.dp)
    ) {
        // ── Title ─────────────────────────────────────────────────────
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Optimizer", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.testTag("opt-title"))
                result?.takeIf { it.wotEntries.isNotEmpty() }?.let { r ->
                    Text(
                        optimizerSubtitle(r),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("opt-subtitle")
                    )
                }
            }
            TqOutlineButton(
                text = if (state.showSettings) "Hide settings" else "Settings",
                onClick = vm::toggleSettings,
                modifier = Modifier.testTag("opt-settings")
            )
        }

        // ── Parameters row ────────────────────────────────────────────
        if (state.showSettings) Card(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text("Optimizer Parameters", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    ParameterField(
                        value = state.toleranceMbarText,
                        onValueChange = vm::onToleranceMbarChanged,
                        label = "MAP Tolerance (mbar)",
                        tooltip = "Maximum allowed deviation between requested boost pressure (pssol) and actual boost pressure (pvdks_w). " +
                            "Log entries within this tolerance are considered \"on-target\" and used for boost control and KFPBRK suggestions. " +
                            "Typical values: 20\u201350 mbar. Lower = stricter matching, fewer data points.",
                        modifier = Modifier.weight(1f)
                    )
                    ParameterField(
                        value = state.ldrxnTargetText,
                        onValueChange = vm::onLdrxnTargetChanged,
                        label = if (isAdaptiveVe) "Target Load (%)" else "LDRXN Target (%)",
                        tooltip = if (isAdaptiveVe) {
                            "Target peak specified engine load (%) for MED17 torque-capping detection. " +
                                "Used to flag samples where rlsol_w falls below target due to torque/load limiters (KFMIOP/KFMIRL, KLMDMXNMOT, or DS1 limits)."
                        } else {
                            "The maximum specified engine load (LDRXN) your tune is targeting. " +
                                "Used by the Intervention Watchdog to detect if rlsol is being capped below this value by torque limiters (KFMIOP/KFMIZUFIL). " +
                                "Set this to match your KFMIRL maximum load axis value."
                        },
                        modifier = Modifier.weight(1f)
                    )
                    ParameterField(
                        value = state.kfldimxOverheadText,
                        onValueChange = vm::onKfldimxOverheadChanged,
                        label = "KFLDIMX Overhead (%)",
                        tooltip = "Percentage headroom added on top of the logged steady-state duty to derive KFLDIMX (the PID I-regulator limit). " +
                            "This gives the PID controller room to make corrections without winding up. " +
                            "Typical values: 5\u201310%. Higher = more PID authority, but risk of overshoot.",
                        modifier = Modifier.weight(1f)
                    )
                    ParameterField(
                        value = state.minThrottleAngleText,
                        onValueChange = vm::onMinThrottleAngleChanged,
                        label = "Min Throttle Angle",
                        tooltip = "Minimum throttle plate angle (wdkba) to qualify a log entry as Wide-Open Throttle (WOT). " +
                            "Only log rows above this threshold are used for analysis. " +
                            "Typical value: 80\u00B0. Lower values include partial-throttle data which may skew results.",
                        modifier = Modifier.weight(1f)
                    )
                    if (!isAdaptiveVe) {
                        ParameterField(
                            value = state.kfurlText,
                            onValueChange = vm::onKfurlChanged,
                            label = if (state.autoKfurl != null) "KFURL (Auto)" else "KFURL",
                            tooltip = "Slope of the rl(ps) characteristic — the VE constant used in the PLSOL/RLSOL " +
                                "pressure\u2194load conversion. This is the single most important constant for simulation accuracy. " +
                                (if (state.autoKfurl != null) "Auto-read from BIN: ${String.format(java.util.Locale.ROOT, "%.4f", state.autoKfurl)}. " else "") +
                                "Default: 0.106. The KFURL Solver can find the optimal value from your log data.",
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Checkbox(
                        checked = state.invertThroughKfldrl,
                        onCheckedChange = vm::onInvertThroughKfldrlChanged,
                        modifier = Modifier.testTag("opt-invert-kfldrl")
                    )
                    Text(
                        "Invert KFLDIMX through KFLDRL⁻¹ (pre-linearization PID I-limit per Bosch LDRPID)",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }

        // ── Load buttons ──────────────────────────────────────────────
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
        ) {
            if (toolLogs != null) {
                val wot = result?.wotEntries.orEmpty()
                ToolLogsBar(
                    toolLogs,
                    facts = wot.takeIf { it.isNotEmpty() }?.let { w ->
                        "%,d WOT rows \u00B7 %,d\u2013%,d rpm".format(java.util.Locale.ROOT, w.size, w.minOf { it.rpm }.toInt(), w.maxOf { it.rpm }.toInt())
                    },
                    modifier = Modifier.weight(1f)
                )
            }

            state.parseDiagnostics?.let { diag ->
                if (diag.missingHeaders.isNotEmpty()) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        "⚠ ${diag.missingHeaders.size} missing header(s)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }

            if (state.showProgress) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp))
            }
        }

        state.logProblem?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(bottom = 8.dp).testTag("opt-log-problem")
            )
        }

        // ── Log header diagnostics (MED17 only) ──────────────────────
        state.parseDiagnostics?.let { diag ->
            if (diag.missingHeaders.isNotEmpty()) {
                Card(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text("Log Header Diagnostics", style = MaterialTheme.typography.labelMedium)
                        Text(
                            "Matched: ${diag.matchedHeaderCount} | Missing: ${diag.missingHeaders.size} | Rows: ${diag.totalRows}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            "Missing: ${diag.missingHeaders.joinToString(", ")}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }

        // ── Status summary ────────────────────────────────────────────
        result?.let { r ->
            Card(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        "Analysis: ${r.wotEntries.size} WOT data points",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.testTag("opt-analysis-summary")
                    )
                    r.boostChannel?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("opt-boost-channel"))
                    }
                    if (r.wotEntries.isEmpty()) {
                        val headerList = if (isAdaptiveVe) {
                            "nmot_w, rl_w, rlsol_w (or rlmds_w), pvdg1_w (or psrg_w), pvds_w, pu_w, tvldste_w (or ldtvm_w), wdkba"
                        } else {
                            "nmot, rl_w, rlsol_w, pvdks_w, pssol_w, pus_w, ldtvm, wdkba"
                        }
                        Text(
                            "No WOT data found. Ensure your log contains the required headers " +
                                "($headerList) " +
                                "and that throttle angle exceeds the minimum threshold.",
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }

        // KFURL: said above every tab, as what depends on it is left out of all of them.
        if (result != null && state.kfurlDefinedTwice) {
            OptNotice(KFURL_MUST_BE_ASSIGNED, Modifier.testTag("opt-kfurl-twice"))
            Spacer(Modifier.height(8.dp))
        }

        // ── Tabbed results ────────────────────────────────────────────
        if (result != null && result.wotEntries.isNotEmpty()) {
            OptTabStrip(state.tabTitles, state.selectedTab, onSelect = vm::selectTab)

            Spacer(Modifier.height(8.dp))

            val twice = state.kfurlDefinedTwice
            when (state.selectedTab) {
                0 -> SignalChainTab(
                    result = result,
                    platform = state.platform,
                    hasVeTab = hasKfpbrk,
                    onOpenTab = vm::openTabByTitle,
                    kfurlDefinedTwice = twice,
                    unassigned = state.unassignedMaps,
                    logsPresent = state.logsPresent,
                    kfldimxConflicts = state.kfldimxConflicts,
                    onWriteChanges = vm::writeSelectedChanges
                )
                1 -> OverviewTab(result, isAdaptiveVe)
                2 -> BoostControlTab(
                    result = result,
                    kfldrlPair = state.kfldrlPair,
                    kfldimxPair = state.kfldimxPair,
                    kfldimxConflicts = state.kfldimxConflicts,
                    kfldimxAxisChoice = state.kfldimxAxisChoice,
                    onKfldimxAxisChoice = vm::onKfldimxAxisChoiceChanged,
                    boostControlMode = state.boostControlMode,
                    onBoostControlModeChange = vm::onBoostControlModeChanged,
                    kfldrq0Pair = state.kfldrq0Pair,
                    kfldrq1Pair = state.kfldrq1Pair,
                    kfldrq2Pair = state.kfldrq2Pair,
                    importedKfldrl = state.importedKfldrl,
                    kfldrlWriteStatus = state.kfldrlWriteStatus,
                    kfldimxWriteStatus = state.kfldimxWriteStatus,
                    onImportFromLdrpid = vm::importKfldrlFromLdrpid,
                    onWriteKfldrl = vm::writeSuggestedKfldrl,
                    onWriteKfldimx = vm::writeSuggestedKfldimx,
                    onWritePidGains = vm::writePidGainsBatch
                )
                3 -> if (hasKfpbrk) VeModelTab(
                    result = result,
                    kfpbrkPair = state.kfpbrkPair,
                    kfpbrknwPair = state.kfpbrknwPair,
                    kfurlDefinedTwice = twice,
                    kfpbrkWriteStatus = state.kfpbrkWriteStatus,
                    onWriteKfpbrk = vm::writeSuggestedKfpbrk
                ) else CalibrationTab(result, state.kfpbrkPair, state.kfmirlPair)
                4 -> if (hasKfpbrk) CalibrationTab(result, state.kfpbrkPair, state.kfmirlPair) else PredictionTab(result, isAdaptiveVe)
                5 -> if (hasKfpbrk) PredictionTab(result, isAdaptiveVe) else PullsTab(result)
                6 -> if (hasKfpbrk) PullsTab(result) else ExportTab(
                    exportStatus = state.exportStatus,
                    onExportXdfPatch = vm::exportXdfPatch,
                    onExportHtmlReport = vm::exportHtmlReport
                )
                7 -> if (hasKfpbrk) ExportTab(
                    exportStatus = state.exportStatus,
                    onExportXdfPatch = vm::exportXdfPatch,
                    onExportHtmlReport = vm::exportHtmlReport
                )
            }
        } else {
            // No logs yet, or none with WOT rows: the chain's shape and why it has no numbers.
            SignalChainTab(
                result = result,
                platform = state.platform,
                hasVeTab = hasKfpbrk,
                onOpenTab = {},
                kfurlDefinedTwice = state.kfurlDefinedTwice,
                unassigned = if (result == null) state.blockingMaps else state.unassignedMaps,
                logsPresent = state.logsPresent,
                isLoading = state.showProgress,
                kfldimxConflicts = state.kfldimxConflicts,
                onWriteChanges = vm::writeSelectedChanges
            )
        }
    }
}


// ── Tab: Export ───────────────────────────────────────────────────────

@Composable
private fun ExportTab(
    exportStatus: String,
    onExportXdfPatch: (File) -> Unit,
    onExportHtmlReport: (File) -> Unit
) {
    val fileChooser = LocalFileChooser.current
    Column(modifier = Modifier.fillMaxWidth()) {
        // The BIN write is on the Signal chain tab ("Changes for draft"); this tab keeps the reports.

        // ── v4: Export Options ────────────────────────────────
        Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            Column(modifier = Modifier.padding(16.dp)) {
                IconSectionTitle(Icons.Filled.Description, "Export Reports")
                Spacer(Modifier.height(12.dp))

                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    // XDF Patch Export
                    TqOutlineButton(text = "Export XDF Patch", onClick = {
                        fileChooser.save("Save XDF Patch", "MxT_corrections.xdf")?.let(onExportXdfPatch)
                    })

                    // HTML Report Export
                    TqOutlineButton(text = "Export HTML Report", onClick = {
                        fileChooser.save("Save HTML Report", "MxT_report.html")?.let(onExportHtmlReport)
                    })
                }

                if (exportStatus.isNotEmpty()) {
                    TaggedMessageRow(exportStatus, modifier = Modifier.padding(top = 8.dp).testTag("opt-export-reports-status"))
                }
            }
        }
    }
}
