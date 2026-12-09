package ui.screens.wdkugdn

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.ui.unit.dp
import data.parser.bin.BinParser
import data.parser.me7log.AlphaNLogParser
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import data.parser.xdf.TableDefinition
import data.preferences.bin.BinFilePreferences
import data.preferences.kfpbrk.KfpbrkPreferences
import data.preferences.kfwdkmsn.KfwdkmsnPreferences
import data.preferences.plsol.PlsolPreferences
import data.preferences.wdkugdn.WdkugdnPreferences
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.alphan.AlphaNDiagnostic
import data.preferences.kfprg.KfprgPreferences
import data.preferences.kfurl.KfurlPreferences
import domain.model.optimizer.KfurlSelection
import domain.model.wdkugdn.Wdkugdn
import domain.model.wdkugdn.WdkugdnCam
import domain.model.wdkugdn.WdkugdnInputs
import data.parser.me7log.WdkugdnLogParser
import data.contract.Me7LogFileContract
import domain.model.wdkugdn.WdkugdnSetup
import java.util.Locale
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.testTag
import ui.components.BinWriteStatus
import ui.components.LocalFileChooser
import ui.components.MapTable
import ui.components.WriteStatusLine
import ui.components.binWriteStatusOf
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import ui.components.WriteTargetNote
import ui.components.binWriteStatusToDraft
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.writeLabel
import ui.components.writeQuestion
import data.project.draft.WriteTarget
import ui.theme.TqTheme

@Composable
fun WdkugdnScreen() {
    val mapList by BinParser.mapList.collectAsState()

    // Track map preference changes
    var wdkugdnVersion by remember { mutableStateOf(0) }
    var kfwdkmsnVersion by remember { mutableStateOf(0) }
    var setupVersion by remember { mutableStateOf(0) }

    LaunchedEffect(Unit) { WdkugdnPreferences.mapChanged.collect { wdkugdnVersion++ } }
    LaunchedEffect(Unit) { KfwdkmsnPreferences.mapChanged.collect { kfwdkmsnVersion++ } }
    // KFURL and KFPRG are the car's setup assignments: choosing one here is the same assignment the setup stores.
    LaunchedEffect(Unit) { KfurlPreferences.mapChanged.collect { setupVersion++ } }
    LaunchedEffect(Unit) { KfprgPreferences.mapChanged.collect { setupVersion++ } }

    val wdkugdnPair = remember(mapList, wdkugdnVersion) { WdkugdnPreferences.getSelectedMap() }
    val kfwdkmsnPair = remember(mapList, kfwdkmsnVersion) { KfwdkmsnPreferences.getSelectedMap() }
    val setup = remember(mapList, setupVersion) {
        WdkugdnSetup.resolve(mapList, KfurlPreferences.getSelectedMap(), KfprgPreferences.getSelectedMap())
    }
    val definitionTitle = wdkugdnPair?.first?.tableName
    val breakpoints = wdkugdnPair?.second?.xAxis?.toList().orEmpty()

    // The cam angle of every breakpoint comes from the logs of this tool, through the column Setup -> Log Headers names;
    // the output is shown at once with the first cam row and recomputed when the logs have been read. Write waits for that.
    // A log without one of the columns refuses the calculation.
    val toolLogs = rememberToolLogs(LogTool.WDKUGDN)
    val camColumn = Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER.header
    var parsedLogs by remember { mutableStateOf<WdkugdnLogParser.Parsed?>(null) }
    var parsedKey by remember { mutableStateOf<String?>(null) }
    val logsKey = toolLogs?.let { "${it.signature}|$camColumn|${Me7LogFileContract.Header.RPM_COLUMN_HEADER.header}|${Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER.header}" }
    LaunchedEffect(logsKey) {
        val logs = toolLogs
        if (logs == null || logs.logs.isEmpty()) {
            parsedLogs = null
            parsedKey = logsKey
            return@LaunchedEffect
        }
        val parsed = withContext(Dispatchers.IO) { WdkugdnLogParser.parse(logs.files) }
        parsedLogs = parsed
        parsedKey = logsKey
    }
    val logsLoading = toolLogs != null && toolLogs.logs.isNotEmpty() && parsedKey != logsKey
    val logRefusal = if (logsLoading) null else parsedLogs?.refusal
    val cam = remember(breakpoints, parsedLogs, camColumn) { WdkugdnCam.bin(breakpoints, parsedLogs?.logs.orEmpty(), camColumn) }
    val noLogs = toolLogs == null || toolLogs.logs.isEmpty()

    val calculation: Wdkugdn.Calculation? = remember(wdkugdnPair, kfwdkmsnPair, setup, cam, logRefusal) {
        val inputs = if (wdkugdnPair != null && kfwdkmsnPair != null && logRefusal == null) setup.inputs(wdkugdnPair.second, kfwdkmsnPair.second) else null
        inputs?.let { Wdkugdn.calculate(it, cam.angles) }
    }
    val outputMap = (calculation as? Wdkugdn.Calculation.Done)?.map
    val refusal = (setup.refusals + listOfNotNull(logRefusal, (calculation as? Wdkugdn.Calculation.Refused)?.reason))
        .takeIf { it.isNotEmpty() && wdkugdnPair != null && kfwdkmsnPair != null }?.joinToString(" ")

    // Write state
    val binFile by BinFilePreferences.file.collectAsState()
    val writeTarget = rememberWriteTarget()
    val binLoaded = binFile.exists() && binFile.isFile
    val wdkugdnConfigured = wdkugdnPair != null
    val kfwdkmsnConfigured = kfwdkmsnPair != null
    val canWrite = outputMap != null && !logsLoading

    var showWriteConfirmation by remember { mutableStateOf(false) }
    var writeStatus by remember { mutableStateOf<BinWriteStatus>(BinWriteStatus.Idle) }

    LaunchedEffect(writeStatus) {
        if (writeStatus == BinWriteStatus.Success) {
            delay(3000)
            writeStatus = BinWriteStatus.Idle
        }
    }

    // Write confirmation dialog
    if (showWriteConfirmation) {
        AlertDialog(
            onDismissRequest = { showWriteConfirmation = false },
            title = { Text(writeTarget.writeQuestion("WDKUGDN")) },
            text = { Text("Are you sure you want to write WDKUGDN to the binary?") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showWriteConfirmation = false
                        if (wdkugdnPair != null && outputMap != null && canWrite) {
                            writeStatus = binWriteStatusToDraft { draftBin ->
                                BinWriter.write(draftBin, wdkugdnPair.first, outputMap)
                            }
                        }
                    }
                ) {
                    Text("Yes")
                }
            },
            dismissButton = {
                TextButton(onClick = { showWriteConfirmation = false }) {
                    Text("No")
                }
            }
        )
    }

    // ── Main layout ───────────────────────────────────────────────────
    var selectedTab by remember { mutableStateOf(0) }

    Column(modifier = Modifier.fillMaxSize()) {
        TabRow(selectedTabIndex = selectedTab) {
            Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 },
                text = { Text("WDKUGDN") })
            Tab(selected = selectedTab == 1, onClick = { selectedTab = 1 },
                text = { Text("Alpha-N Diagnostic") })
        }

        when (selectedTab) {
            0 -> WdkugdnTab(
                outputMap = outputMap,
                definitionTitle = definitionTitle,
                setup = setup,
                refusal = refusal,
                breakpoints = breakpoints,
                camUsed = (calculation as? Wdkugdn.Calculation.Done)?.cam,
                cam = cam,
                noLogs = noLogs,
                logsLoading = logsLoading,
                wdkugdnConfigured = wdkugdnConfigured,
                kfwdkmsnConfigured = kfwdkmsnConfigured,
                binLoaded = binLoaded,
                binFileName = if (binLoaded) binFile.name else "Not loaded",
                canWrite = canWrite,
                onWriteClick = { showWriteConfirmation = true },
                writeTarget = writeTarget,
                writeStatus = writeStatus
            )
            1 -> AlphaNDiagnosticTab()
        }
    }
}

// ── Tab 1: WDKUGDN ───────────────────────────────────────────────────

private fun trimmed(v: Double): String = String.format(Locale.ROOT, "%.1f", v)

@Composable
private fun WdkugdnTab(
    outputMap: Map3d?,
    definitionTitle: String?,
    setup: WdkugdnSetup,
    refusal: String?,
    breakpoints: List<Double>,
    camUsed: List<Double>?,
    cam: WdkugdnCam.Result,
    noLogs: Boolean,
    logsLoading: Boolean,
    wdkugdnConfigured: Boolean,
    kfwdkmsnConfigured: Boolean,
    binLoaded: Boolean,
    binFileName: String,
    canWrite: Boolean,
    onWriteClick: () -> Unit,
    writeTarget: WriteTarget,
    writeStatus: BinWriteStatus
) {
    val muted = TqTheme.colors.text2
    val pickNeeded = setup.kfurlNeedsChoice || setup.kfprgNeedsChoice
    Column(modifier = Modifier.fillMaxSize()) {
        // ── WDKUGDN table fills available space ───────────────────────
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

            if (wdkugdnConfigured && kfwdkmsnConfigured && setup.kfurlNeedsChoice) {
                TablePicker("KFURL", "kfurl", setup.kfurlCandidates.map { it.first }) { KfurlPreferences.setSelectedMap(it) }
            }
            if (wdkugdnConfigured && kfwdkmsnConfigured && setup.kfprgNeedsChoice) {
                TablePicker("KFPRG", "kfprg", setup.kfprgCandidates.map { it.first }) { KfprgPreferences.setSelectedMap(it) }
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
                CamRow(breakpoints, camUsed, cam, noLogs, logsLoading, muted)
                Text(
                    text = "pspvdk 0.95, pvdk 1013 hPa, 0 °C (FR BGMSZS / FUEDK)",
                    style = MaterialTheme.typography.bodySmall, color = muted,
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

        // ── Action bar ────────────────────────────────────────────────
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

                // Prerequisites
                PrerequisiteRow(
                    label = "WDKUGDN map",
                    detail = if (wdkugdnConfigured) definitionTitle ?: "Configured" else "Not configured",
                    met = wdkugdnConfigured
                )

                PrerequisiteRow(
                    label = "KFWDKMSN map",
                    detail = if (kfwdkmsnConfigured) "Configured" else "Not configured",
                    met = kfwdkmsnConfigured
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
                    detail = if (binLoaded) binFileName else "Not loaded",
                    met = binLoaded
                )

                Spacer(modifier = Modifier.height(12.dp))

                // Write action
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = onWriteClick,
                        enabled = binLoaded && wdkugdnConfigured && kfwdkmsnConfigured && canWrite && writeTarget.isWritable
                    ) {
                        Text(writeTarget.writeLabel("WDKUGDN"))
                    }

                    Spacer(modifier = Modifier.width(12.dp))

                    WriteStatusLine(
                        status = writeStatus,
                        modifier = Modifier.testTag("wdkugdn-write-status")
                    )
                }
                WriteTargetNote(writeTarget)

                if (!wdkugdnConfigured || !kfwdkmsnConfigured) {
                    Text(
                        text = "Configure the WDKUGDN and KFWDKMSN map definitions in the Configuration screen.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
                if (logsLoading) {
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

/** The cam angle each breakpoint was calculated at, the column it came from, and the breakpoints that had none. */
@Composable
private fun CamRow(
    breakpoints: List<Double>,
    used: List<Double>?,
    cam: WdkugdnCam.Result,
    noLogs: Boolean,
    loading: Boolean,
    muted: Color,
) {
    Text(
        text = if (noLogs) "cam: first cam row; no log of this car to read ${cam.column} from"
        else "cam: ${cam.column} (°KW, mean of the WOT samples, wdkba ≥ ${WdkugdnCam.WOT_MIN_THROTTLE.toInt()})",
        style = MaterialTheme.typography.bodySmall, color = muted,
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
        val first = used?.firstOrNull()?.let { trimmed(it) } ?: "-"
        val rpms = uncovered.joinToString(", ") { breakpoints[it].toInt().toString() }
        Text(
            text = if (noLogs) "No log of this car to read ${cam.column} from: first cam row ($first °KW) used at $rpms rpm"
            else "No WOT sample with ${cam.column} at $rpms rpm: first cam row ($first °KW) used",
            style = MaterialTheme.typography.bodySmall, color = TqTheme.colors.warn,
            modifier = Modifier.testTag("wdkugdn-cam-fallback")
        )
    }
}

/** The definition file holds this table more than once: the user names the one this car uses (the setup assignment). */
@Composable
private fun TablePicker(name: String, tag: String, candidates: List<TableDefinition>, onPick: (TableDefinition) -> Unit) {
    Surface(shape = MaterialTheme.shapes.medium, tonalElevation = 1.dp, modifier = Modifier.fillMaxWidth().testTag("wdkugdn-$tag-picker")) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                "The definitions hold $name ${candidates.size} times. Choose the one this car uses; WDKUGDN is not calculated until you do.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface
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
private fun AlphaNDiagnosticTab() {
    val scope = rememberCoroutineScope()
    val mapList by BinParser.mapList.collectAsState()
    var alphaNResult by remember { mutableStateOf<AlphaNDiagnostic.AlphaNResult?>(null) }
    var isLoading by remember { mutableStateOf(false) }
    var loadedFileName by remember { mutableStateOf<String?>(null) }

    // Read current KFURL, displacement, and KFPBRK map from preferences/BIN
    val currentKfurl = PlsolPreferences.kfurl
    val displacement = PlsolPreferences.displacement

    // Resolve KFURL Pair<TableDefinition, Map3d> from BIN
    val kfurlPair: Pair<TableDefinition, Map3d>? = remember(mapList) {
        mapList.find {
            it.first.tableName.equals("KFURL", ignoreCase = true) ||
                it.first.tableName.contains("KFURL", ignoreCase = true)
        }
    }
    val currentKfurlMap = kfurlPair?.second
    val kfurlTableDef = kfurlPair?.first

    // Resolve KFPBRK Pair<TableDefinition, Map3d> from preferences
    val kfpbrkPair: Pair<TableDefinition, Map3d>? = remember(mapList) {
        KfpbrkPreferences.getSelectedMap()
    }
    val kfpbrkMap = kfpbrkPair?.second
    val kfpbrkTableDef = kfpbrkPair?.first

    // BIN file state
    val binFile by BinFilePreferences.file.collectAsState()
    val writeTarget = rememberWriteTarget()
    val binLoaded = binFile.exists() && binFile.isFile

    // Write state for KFURL
    var showWriteKfurlConfirmation by remember { mutableStateOf(false) }
    var writeKfurlStatus by remember { mutableStateOf<BinWriteStatus>(BinWriteStatus.Idle) }

    // Write state for KFPBRK
    var showWriteKfpbrkConfirmation by remember { mutableStateOf(false) }
    var writeKfpbrkStatus by remember { mutableStateOf<BinWriteStatus>(BinWriteStatus.Idle) }

    LaunchedEffect(writeKfurlStatus) {
        if (writeKfurlStatus == BinWriteStatus.Success) { delay(3000); writeKfurlStatus = BinWriteStatus.Idle }
    }
    LaunchedEffect(writeKfpbrkStatus) {
        if (writeKfpbrkStatus == BinWriteStatus.Success) { delay(3000); writeKfpbrkStatus = BinWriteStatus.Idle }
    }

    // Write confirmation dialogs
    if (showWriteKfurlConfirmation) {
        AlertDialog(
            onDismissRequest = { showWriteKfurlConfirmation = false },
            title = { Text(writeTarget.writeQuestion("KFURL")) },
            text = { Text("Are you sure you want to write the suggested KFURL to the binary?") },
            confirmButton = {
                TextButton(onClick = {
                    showWriteKfurlConfirmation = false
                    val suggestedMap = alphaNResult?.suggestedKfurlMap
                    if (suggestedMap != null && kfurlTableDef != null) {
                        writeKfurlStatus = binWriteStatusToDraft { draftBin ->
                            BinWriter.write(draftBin, kfurlTableDef, suggestedMap)
                        }
                    }
                }) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = { showWriteKfurlConfirmation = false }) { Text("No") }
            }
        )
    }

    if (showWriteKfpbrkConfirmation) {
        AlertDialog(
            onDismissRequest = { showWriteKfpbrkConfirmation = false },
            title = { Text(writeTarget.writeQuestion("KFPBRK")) },
            text = { Text("Are you sure you want to write the suggested KFPBRK to the binary?") },
            confirmButton = {
                TextButton(onClick = {
                    showWriteKfpbrkConfirmation = false
                    val suggestedMap = alphaNResult?.suggestedKfpbrkMap
                    if (suggestedMap != null && kfpbrkTableDef != null) {
                        writeKfpbrkStatus = binWriteStatusToDraft { draftBin ->
                            BinWriter.write(draftBin, kfpbrkTableDef, suggestedMap)
                        }
                    }
                }) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = { showWriteKfpbrkConfirmation = false }) { Text("No") }
            }
        )
    }

    // Helper to run analysis with VE solver parameters
    fun runAnalysis(logData: Map<data.contract.Me7LogFileContract.Header, List<Double>>) {
        alphaNResult = AlphaNDiagnostic.analyze(
            logData = logData,
            currentKfurl = currentKfurl,
            displacement = displacement,
            kfpbrkMap = kfpbrkMap,
            currentKfurlMap = currentKfurlMap
        )
    }

    // The open car's logs: its revision's logs are analysed as soon as the tab opens.
    val toolLogs = rememberToolLogs(LogTool.WDKUGDN)
    LaunchedEffect(toolLogs?.signature) {
        val logs = toolLogs ?: return@LaunchedEffect
        if (logs.logs.isEmpty()) return@LaunchedEffect
        isLoading = true
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            loadedFileName = logs.label
            val logData = AlphaNLogParser.parseLogFiles(logs.files)
            runAnalysis(logData)
        }
        isLoading = false
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header / explanation card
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
                    Icon(Icons.Filled.Info, contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(14.dp).padding(top = 1.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "Also log pvdks_w and pus_w to enable VE model suggestions (KFURL, KFPRG, KFPBRK).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.Top) {
                    Icon(Icons.Filled.Warning, contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(14.dp).padding(top = 1.dp))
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

        // Load buttons
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            toolLogs?.let { ToolLogsBar(it, modifier = Modifier.weight(1f)) }

            if (isLoading) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp))
            }
        }

        if (loadedFileName != null && alphaNResult == null && !isLoading) {
            Text(
                text = "Could not analyze: log must contain nmot, mshfm_w, and msdk_w columns.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }

        // Results
        alphaNResult?.let { result ->
            // Severity card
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

                    // Stats row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        StatItem("Samples", result.totalSamples.toString())
                        StatItem("Avg Error", String.format("%.1f%%", result.avgErrorPercent))
                        StatItem("RMS Error", String.format("%.1f%%", result.rmsErrorPercent))
                        StatItem("Max Error", String.format("%.1f%%", result.maxErrorPercent))
                    }

                    if (result.estimatedMultiplicativeCorrection != null) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Estimated multiplicative correction: ${String.format("%.3f", result.estimatedMultiplicativeCorrection)} " +
                                "(${String.format("%+.1f%%", (result.estimatedMultiplicativeCorrection - 1.0) * 100)})",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    if (result.estimatedAdditiveCorrection != null) {
                        Text(
                            text = "Estimated additive correction: ${String.format("%.1f", result.estimatedAdditiveCorrection)} kg/h",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            // Per-RPM breakdown table
            if (result.rpmBins.isNotEmpty()) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    tonalElevation = 1.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "Per-RPM Breakdown",
                            style = MaterialTheme.typography.titleSmall
                        )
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
                                TableCell(String.format("%.0f", bin.avgMshfm), Modifier.weight(1f))
                                TableCell(String.format("%.0f", bin.avgMsdk), Modifier.weight(1f))
                                TableCell(
                                    String.format("%+.1f", bin.avgErrorPercent),
                                    Modifier.weight(1f),
                                    color = when {
                                        kotlin.math.abs(bin.avgErrorPercent) <= 5.0 -> MaterialTheme.colorScheme.tertiary
                                        kotlin.math.abs(bin.avgErrorPercent) <= 15.0 -> MaterialTheme.colorScheme.primary
                                        else -> MaterialTheme.colorScheme.error
                                    }
                                )
                                TableCell(
                                    String.format("%.1f", bin.rmsErrorPercent),
                                    Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
            }

            // ── KFURL Map Table Card ──────────────────────────────────
            if (result.suggestedKfurlMap != null) {
                result.kfurlSuggestion?.let { suggestion ->
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        tonalElevation = 2.dp,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = "KFURL — VE Slope (Suggested Correction)",
                                style = MaterialTheme.typography.titleSmall
                            )
                            Spacer(modifier = Modifier.height(8.dp))

                            // Stats row
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceEvenly
                            ) {
                                StatItem("Current RMSE", String.format("%.2f%%", suggestion.currentRmse))
                                StatItem("Suggested RMSE", String.format("%.2f%%", suggestion.suggestedRmse))
                                StatItem("Reduction", String.format("%.1f%%", suggestion.errorReductionPercent))
                            }

                            // Current (input) table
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

                            // Suggested (output) table
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = "KFURL (Suggested)",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Box(modifier = Modifier.fillMaxWidth().heightIn(max = 200.dp)) {
                                MapTable(map = result.suggestedKfurlMap, editable = false)
                            }

                            // Write action
                            Spacer(modifier = Modifier.height(12.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Button(
                                    onClick = { showWriteKfurlConfirmation = true },
                                    enabled = binLoaded && kfurlTableDef != null && writeTarget.isWritable
                                ) {
                                    Text(writeTarget.writeLabel("KFURL"))
                                }

                                Spacer(modifier = Modifier.width(12.dp))

                                WriteStatusLine(
                                    status = writeKfurlStatus,
                                    modifier = Modifier.testTag("kfurl-write-status")
                                )
                            }
                            WriteTargetNote(writeTarget)

                            if (kfurlTableDef == null) {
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

            // ── KFPBRK Map Table Card ─────────────────────────────────
            if (result.suggestedKfpbrkMap != null) {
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

                                // Per-RPM correction factors summary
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
                                            "×${String.format("%.3f", c.correctionFactor)}",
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

                                // Current (input) table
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

                                // Suggested (output) table
                                Spacer(modifier = Modifier.height(12.dp))
                                Text(
                                    text = "KFPBRK (Suggested)",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Box(modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp)) {
                                    MapTable(map = result.suggestedKfpbrkMap, editable = false)
                                }

                                Spacer(modifier = Modifier.height(4.dp))
                                Row(verticalAlignment = Alignment.Top) {
                                    Icon(Icons.Filled.Warning, contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(14.dp).padding(top = 1.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        text = "KFPBRK suggestions are preliminary — verify with Optimizer WOT logs for higher confidence.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }

                                // Write action
                                Spacer(modifier = Modifier.height(12.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Button(
                                        onClick = { showWriteKfpbrkConfirmation = true },
                                        enabled = binLoaded && kfpbrkTableDef != null && writeTarget.isWritable
                                    ) {
                                        Text(writeTarget.writeLabel("KFPBRK"))
                                    }

                                    Spacer(modifier = Modifier.width(12.dp))

                                    WriteStatusLine(
                                        status = writeKfpbrkStatus,
                                        modifier = Modifier.testTag("kfpbrk-write-status")
                                    )
                                }
                                WriteTargetNote(writeTarget)

                                if (kfpbrkTableDef == null) {
                                    Text(
                                        text = "KFPBRK not configured. Select the KFPBRK map in the Configuration screen.",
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

            // ── KFPRG Suggestion Card (text-only — scalar/per-RPM) ────
            result.kfprgSuggestion?.let { kfprg ->
                if (kfprg.errorReductionPercent > 2.0) {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        tonalElevation = 2.dp,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = "KFPRG — Residual Gas Offset (Suggested)",
                                style = MaterialTheme.typography.titleSmall
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceEvenly
                            ) {
                                StatItem("Current RMSE", String.format("%.2f%%", kfprg.currentRmse))
                                StatItem("Suggested", String.format("%.0f hPa", kfprg.optimalKfprg))
                                StatItem("New RMSE", String.format("%.2f%%", kfprg.suggestedRmse))
                                StatItem("Reduction", String.format("%.1f%%", kfprg.errorReductionPercent))
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Row(verticalAlignment = Alignment.Top) {
                                Icon(Icons.Filled.Info, contentDescription = null,
                                    tint = MaterialTheme.colorScheme.tertiary,
                                    modifier = Modifier.size(14.dp).padding(top = 1.dp))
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
                                            text = "Per-RPM KFPRG (varies by ${String.format("%.0f", range)} hPa):",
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
                                                TableCell(String.format("%.0f", value), Modifier.weight(1f))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Recommendations card
            if (result.recommendations.isNotEmpty()) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    tonalElevation = 1.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "Recommendations",
                            style = MaterialTheme.typography.titleSmall
                        )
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
        Text(text = label, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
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
    color: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurface
) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = color,
        modifier = modifier.padding(vertical = 2.dp)
    )
}

// ── Shared Composables ────────────────────────────────────────────────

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
            modifier = Modifier.width(110.dp)
        )

        Text(
            text = detail,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
