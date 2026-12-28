package ui.screens.openloop

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import data.project.draft.WriteTarget
import di.rememberOpenLoopViewModel
import domain.model.openloopfueling.align.LogAlignment
import domain.model.openloopfueling.align.LogPairKey
import domain.model.openloopfueling.align.OpenLoopLogMatch
import domain.model.openloopfueling.align.OpenLoopLogMatches
import domain.model.openloopfueling.correction.OpenLoopMlhfmCorrection
import domain.port.BinWriteOutcome
import domain.port.OpenLoopFilterSettings
import kotlinx.coroutines.delay
import org.apache.commons.math3.stat.descriptive.moment.Mean
import ui.components.BinWriteStatus
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.PageWithWriteBand
import ui.components.ParameterField
import ui.components.ScatterPlot
import ui.components.WriteBand
import ui.components.parseDecimalOrNull
import ui.components.rememberWriteTarget
import ui.navigation.CarSection
import ui.navigation.LocalNavigationState
import ui.screens.fueling.CurveChoice
import ui.screens.fueling.CurveChoiceRow
import ui.screens.fueling.Med9MlhfmUnavailable
import ui.screens.fueling.MlhfmChartAndTables
import ui.screens.fueling.mlhfmSeries
import ui.screens.fueling.PolynomialFitBandControls
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogs
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.screens.projects.LinkText
import ui.theme.TqTheme
import ui.theme.chartBlue
import ui.theme.chartGreen
import ui.theme.chartRed

private fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

/**
 * Open-Loop MLHFM calibration screen.
 *
 * Pure declarative Compose view backed by [OpenLoopViewModel] (injected via Koin `CarScope`
 * or supplied explicitly in fake-backed tests).
 */
@Composable
fun OpenLoopScreen(
    initialTab: Int = 0,
    initialLogSubTab: Int = 0,
    initialCorrectionSubTab: Int = 0,
    autoFitDegree: Int? = null,
    viewModel: OpenLoopViewModel? = null,
) {
    val vm = viewModel ?: rememberOpenLoopViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()
    val tq = TqTheme.colors

    var showFilterDialog by remember { mutableStateOf(false) }
    var logSubTab by remember(initialLogSubTab) { mutableStateOf(initialLogSubTab.coerceIn(0, 2)) }
    var alignmentPair by remember { mutableStateOf<LogPairKey?>(null) }

    LaunchedEffect(vm, initialTab) {
        if (initialTab != 0) vm.setInitialTab(initialTab)
    }
    LaunchedEffect(state.mlhfmWriteOutcome) {
        if (state.mlhfmWriteOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccessMlhfmWriteOutcome()
        }
    }
    LaunchedEffect(state.correctionWriteOutcome) {
        if (state.correctionWriteOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccessCorrectionWriteOutcome()
        }
    }

    var autoFitDone by remember(autoFitDegree) { mutableStateOf(false) }
    LaunchedEffect(autoFitDegree, state.correction) {
        val correction = state.correction
        if (autoFitDegree != null && !autoFitDone && correction != null && correction.correctedMlhfm.yAxis.isNotEmpty()) {
            autoFitDone = true
            vm.autoFitPolynomial(autoFitDegree)
        }
    }

    val me7Logs = rememberToolLogs(LogTool.OPEN_LOOP)
    val afrLogs = rememberToolLogs(LogTool.OPEN_LOOP_AFR)
    LaunchedEffect(me7Logs?.signature) {
        val logs = me7Logs ?: return@LaunchedEffect
        vm.onMe7ToolLogsChanged(logs.signature, logs.files)
    }
    LaunchedEffect(afrLogs?.signature) {
        val logs = afrLogs ?: return@LaunchedEffect
        vm.onAfrToolLogsChanged(logs.signature, logs.files)
    }

    val tabTitles = listOf("MLHFM", "Correction", "Logs")

    if (!state.hasMlhfmCapability) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ui.components.tq.TqViewPills(
                    views = tabTitles.indices.toList(),
                    selected = 0,
                    onSelect = {},
                    label = { tabTitles[it] },
                    enabled = { it == 0 },
                    optionTag = { "ol-tab-$it" },
                )
            }
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 24.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Med9MlhfmUnavailable("ol-platform-unavailable")
                LogBars(state, me7Logs, afrLogs)
            }
        }
        return
    }

    val bandReason = when {
        !state.binLoaded -> "Load a BIN file to write."
        state.mapError != null -> state.mapError
        !state.hasMap -> "MLHFM is not in this definition"
        else -> null
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Stationary header with both log bars and a fixed-height matching-progress slot.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                ui.components.tq.TqViewPills(
                    views = tabTitles.indices.toList(),
                    selected = state.selectedTab.coerceIn(0, tabTitles.lastIndex),
                    onSelect = { vm.selectTab(it) },
                    label = { tabTitles[it] },
                    enabled = { state.isTabEnabled(it) },
                    optionTag = { "ol-tab-$it" },
                )
                ui.components.tq.TqOutlineButton(
                    text = "Configure Filter",
                    onClick = { showFilterDialog = true },
                    size = ui.components.tq.TqButtonSize.SMALL,
                    modifier = Modifier.testTag("ol-configure-filter"),
                )
            }
            LogBars(state, me7Logs, afrLogs)
            Box(modifier = Modifier.fillMaxWidth().height(4.dp)) {
                if (state.readingLogs) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxSize())
                }
            }
        }

        PageWithWriteBand(
            modifier = Modifier.weight(1f),
            band = {
                WriteBand(
                    title = state.startingMlhfm?.let { "MLHFM · " + state.housing.onCarMm?.let(state.housing::label) }
                        ?: "MLHFM",
                    what = "MLHFM",
                    target = writeTarget,
                    onWrite = { vm.writeFromMlhfmTab(writeTarget) },
                    enabled = state.binLoaded && state.hasMap && vm.hasChangeToWrite(state),
                    pending = state.rereadPending || state.readingLogs || state.correcting,
                    idle = bandReason == null && !state.housing.fileUnknown && state.correction == null,
                    reason = bandReason ?: state.writeRefusal,
                    status = state.mlhfmWriteOutcome.toWriteStatus(),
                    modifier = Modifier.testTag("ol-write-band"),
                    controls = {
                        PolynomialFitBandControls(
                            prefix = "ol",
                            degreeText = state.polynomialDegreeText,
                            enforceMonotone = state.enforceMonotone,
                            fitEnabled = state.hasCorrection && !state.onStartingCurve,
                            onDegreeChange = { vm.updatePolynomialDegreeText(it) },
                            onStepDegree = { vm.stepPolynomialDegree(it) },
                            onMonotoneChange = { vm.setEnforceMonotone(it) },
                            onFit = { vm.fitPolynomial(state.polynomialDegreeText, state.enforceMonotone) },
                        )
                    },
                )
            },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Surface per-file missing-column warnings across all views including default MLHFM (#307).
                LogProblem(state.logProblem, "ol-log-problem")
                LogProblem(state.afrProblem, "ol-afr-log-problem")
                state.fitError?.let { msg ->
                    ui.components.tq.Plate(variant = ui.components.tq.PlateVariant.Amber, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = msg,
                            style = TqTheme.typography.bodySmall,
                            color = tq.bad,
                            modifier = Modifier.testTag("ol-fit-error"),
                        )
                    }
                }

                when (state.selectedTab) {
                    0 -> OpenLoopMlhfmView(
                        state = state,
                        me7Logs = me7Logs,
                        onAlign = { key ->
                            alignmentPair = key
                            logSubTab = 2
                            vm.selectTab(2)
                        },
                        onEdited = { vm.editMlhfm(it) },
                        onMapPasted = { vm.pasteMlhfm(it) },
                        onResetEdited = { vm.resetEditedMlhfm() },
                        onChooseCurve = { vm.chooseCurve(it) },
                    )
                    1 -> OpenLoopCorrectionView(correction = state.correction)
                    2 -> OpenLoopLogsView(
                        state = state,
                        logSubTab = logSubTab,
                        onSelectSubTab = { logSubTab = it },
                        alignmentPair = alignmentPair,
                        onSelectAlignmentPair = { alignmentPair = it },
                        onOffset = vm::setManualOffset,
                    )
                }

                if (state.selectedTab == 0 && state.hasMap) {
                    ui.screens.fueling.MafHousingPlate(
                        state.housing,
                        onInFile = vm::setHousingInFile,
                        onOnCar = vm::setHousingOnCar,
                        onRetry = vm::retryHousingSave,
                    )
                }
            }
        }
    }

    if (showFilterDialog) {
        OpenLoopFilterDialog(
            initial = state.filterSettings,
            onDismiss = { showFilterDialog = false },
            onApply = { updated ->
                vm.saveFilterSettings(updated).also { error -> if (error == null) showFilterDialog = false }
            },
        )
    }
}

@Composable
private fun OpenLoopMlhfmView(
    state: OpenLoopUiState,
    me7Logs: ToolLogs?,
    onAlign: (LogPairKey) -> Unit,
    onEdited: (domain.math.map.Map3d) -> Unit,
    onMapPasted: (domain.math.map.Map3d) -> String?,
    onResetEdited: () -> Unit,
    onChooseCurve: (CurveChoice) -> Unit,
) {
    val tq = TqTheme.colors
    val nav = LocalNavigationState.current

    if (state.mapError != null) {
        ui.components.tq.Plate(variant = ui.components.tq.PlateVariant.Amber, modifier = Modifier.fillMaxWidth()) {
            Text(state.mapError, style = TqTheme.typography.bodyMedium, color = tq.bad)
        }
        return
    }

    if (!state.hasMap) {
        ui.components.tq.Plate(variant = ui.components.tq.PlateVariant.Amber, modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("MLHFM is not in this definition", style = TqTheme.typography.bodyMedium, color = tq.text)
                ui.components.tq.TqOutlineButton(
                    text = "Open Setup",
                    onClick = { nav?.openCarSection(CarSection.Setup) },
                    size = ui.components.tq.TqButtonSize.SMALL,
                )
            }
        }
        return
    }

    val correction = state.correction
    val effective = state.effectiveMlhfm
    val file = state.mlhfmPair?.second
    // Without a correction the logs' pairing is what there is to show, with or without a curve beside it.
    val pairing: @Composable () -> Unit = {
        ui.components.tq.Plate(modifier = Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val emptyMessage = when {
                    me7Logs != null && me7Logs.logs.isEmpty() ->
                        if (me7Logs.available.values.all { it.isEmpty() }) "No logs yet" else "No logs selected"
                    state.hasMe7Logs && !state.hasAfrLogs -> "No wideband lambda in these logs"
                    state.matches.logs.isNotEmpty() -> null
                    else -> "No correction data available."
                }
                if (emptyMessage != null) {
                    Text(emptyMessage, style = TqTheme.typography.bodyMedium, color = tq.text2)
                }
                if (state.matches.logs.isNotEmpty()) {
                    LogMatches(state.matches, onAlign = onAlign)
                }
            }
        }
    }
    if (file == null || effective == null) {
        pairing()
        return
    }
    if (correction == null) pairing()

    val allSeries = remember(file, correction, state.startingMlhfm, state.housing, state.activeRevisionLabel, tq) {
        mlhfmSeries(
            tq, state.activeRevisionLabel, file,
            starting = state.startingMlhfm,
            startingLabel = state.housing.onCarMm?.let(state.housing::label),
            corrected = correction?.correctedMlhfm,
            fitted = correction?.fitMlhfm,
        )
    }

    if (state.showCurveChoice) CurveChoiceRow("ol", state.curveChoice, onChooseCurve)

    MlhfmChartAndTables(
        series = allSeries,
        original = file,
        calculated = effective,
        onEdited = onEdited,
        onMapPasted = onMapPasted,
        onReset = if (state.edited != null) onResetEdited else null,
    )
}

@Composable
private fun OpenLoopCorrectionView(correction: OpenLoopMlhfmCorrection?) {
    val tq = TqTheme.colors
    if (correction == null) {
        ui.components.tq.Plate(modifier = Modifier.fillMaxWidth()) {
            Text("No correction data available.", style = TqTheme.typography.bodyMedium, color = tq.text2)
        }
        return
    }
    ui.components.tq.Plate(modifier = Modifier.fillMaxWidth()) {
        Box(modifier = Modifier.fillMaxWidth().height(460.dp)) {
            OpenLoopAfrCorrectionChart(correction)
        }
    }
}

@Composable
private fun OpenLoopLogsView(
    state: OpenLoopUiState,
    logSubTab: Int,
    onSelectSubTab: (Int) -> Unit,
    alignmentPair: LogPairKey?,
    onSelectAlignmentPair: (LogPairKey) -> Unit,
    onOffset: (LogPairKey, Double?) -> Unit,
) {
    val logSubTabs = listOf("Fueling", "Airflow", "Alignment")
    ui.components.tq.TqSegmented(
        options = logSubTabs.indices.toList(),
        selected = logSubTab.coerceIn(0, 2),
        onSelect = onSelectSubTab,
        label = { logSubTabs[it] },
        optionTag = { "ol-log-tab-$it" },
    )

    when (logSubTab) {
        0 -> {
            ui.components.tq.Plate(modifier = Modifier.fillMaxWidth()) {
                Box(modifier = Modifier.fillMaxWidth().height(400.dp)) {
                    FuelingChart(state.fuelingPlot)
                }
            }
            if (state.matches.logs.isNotEmpty()) {
                ui.components.tq.Plate(modifier = Modifier.fillMaxWidth()) {
                    LogMatches(state.matches) { key ->
                        onSelectAlignmentPair(key)
                        onSelectSubTab(2)
                    }
                }
            }
        }
        1 -> {
            ui.components.tq.Plate(modifier = Modifier.fillMaxWidth()) {
                Box(modifier = Modifier.fillMaxWidth().height(400.dp)) {
                    AirflowChart(state.airflowPlot)
                }
            }
            if (state.matches.logs.isNotEmpty()) {
                ui.components.tq.Plate(modifier = Modifier.fillMaxWidth()) {
                    LogMatches(state.matches) { key ->
                        onSelectAlignmentPair(key)
                        onSelectSubTab(2)
                    }
                }
            }
        }
        2 -> OpenLoopAlignmentTab(
            state = state,
            selected = alignmentPair,
            onSelect = onSelectAlignmentPair,
            onOffset = onOffset,
            logs = {},
        )
    }
}

@Composable
private fun LogProblem(problem: String?, tag: String) {
    if (problem == null) return
    ui.components.tq.Plate(variant = ui.components.tq.PlateVariant.Amber, modifier = Modifier.fillMaxWidth()) {
        Text(
            text = problem,
            style = TqTheme.typography.bodySmall,
            color = TqTheme.colors.bad,
            modifier = Modifier.testTag(tag),
        )
    }
}

@Composable
private fun LogBars(state: OpenLoopUiState, me7Logs: ToolLogs?, afrLogs: ToolLogs?) {
    if (me7Logs == null && afrLogs == null) return
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        me7Logs?.let { SourceBar("ME7", it, state.me7FileNames, "ol-log-file") }
        afrLogs?.let { SourceBar("Zeitronix", it, state.afrFileNames, "ol-afr-log-file") }
    }
}

/** A log bar behind the name of the logs it holds: two bars both reading "3 logs from Rev. 0" look the same. */
@Composable
private fun SourceBar(source: String, logs: ToolLogs, fileNames: List<String>, fileTag: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        // With no logs the bar's own words already name Zeitronix.
        Box(Modifier.width(96.dp).alignByBaseline()) {
            if (source !in logs.label) ui.components.tq.Kicker(source)
        }
        Column(Modifier.weight(1f).alignByBaseline(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ToolLogsBar(logs = logs, facts = null)
            LoadedFile(fileNames, fileTag)
        }
    }
}

/** Names the file when a bar reads just one; with more, the bar's count says enough. */
@Composable
private fun LoadedFile(names: List<String>, tag: String) {
    val name = names.singleOrNull() ?: return
    Text(name, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text3, modifier = Modifier.testTag(tag))
}

/** One line per ME7 log: its open-loop pulls and the Zeitronix logs recorded with it. */
@Composable
private fun LogMatches(matches: OpenLoopLogMatches, onAlign: (LogPairKey) -> Unit) {
    if (matches.logs.isEmpty()) return
    val tq = TqTheme.colors
    Column(
        Modifier.fillMaxWidth().heightIn(max = 160.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        matches.logs.forEachIndexed { i, log ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    log.describe(),
                    style = TqTheme.typography.bodySmall,
                    color = when {
                        log.measuredPulls > 0 -> tq.ok
                        log.openLoopPulls > 0 && log.widebands.isNotEmpty() -> tq.bad
                        else -> tq.text2
                    },
                    modifier = Modifier.weight(1f, fill = false).testTag("ol-match-$i"),
                )
                log.widebands.firstOrNull()?.let {
                    LinkText(
                        "Align", { onAlign(LogPairKey(log.id, it.id)) },
                        Modifier.testTag("ol-match-align-$i").semantics { role = Role.Button; contentDescription = "Align ${log.name}" },
                    )
                }
            }
        }
    }
}

internal fun OpenLoopLogMatch.describe(): String {
    val pulls = if (openLoopPulls == 1) "1 open-loop pull" else "$openLoopPulls open-loop pulls"
    return "$name: " + when {
        openLoopPulls == 0 -> "no open-loop pulls"
        hasOwnWideband -> "$measuredPulls of $pulls measured by its own wideband"
        measuredPulls > 0 -> "$measuredPulls of $pulls measured by ${measuredBy.joinToString(" and ")}"
        aligned.isNotEmpty() -> "$pulls, none of them in ${aligned.joinToString(" or ") { it.name }}"
        widebands.isNotEmpty() -> "$pulls, no matching Zeitronix log. " + widebands.first().let {
            "${it.name}: ${(it.alignment as LogAlignment.Refused).text}."
        }
        else -> pulls
    }
}

@Composable
private fun FuelingChart(fuelingPlot: OpenLoopFuelingPlot) {
    val tq = TqTheme.colors
    val series = remember(fuelingPlot, tq) {
        buildList {
            for ((_, points) in fuelingPlot.desiredAfrSeries) {
                add(ChartSeries("Desired AFR", points, tq.violet, showLine = true, showPoints = false))
            }
            for ((_, points) in fuelingPlot.actualAfrSeries) {
                add(ChartSeries("Actual AFR", points, tq.chartRed, showLine = true, showPoints = false))
            }
        }
    }

    LineChart(
        series = series,
        title = "Fueling",
        xAxisLabel = "RPM",
        yAxisLabel = "AFR",
    )
}

@Composable
private fun AirflowChart(airflowPlot: OpenLoopAirflowPlot) {
    val tq = TqTheme.colors
    val series = remember(airflowPlot, tq) {
        buildList {
            for ((_, points) in airflowPlot.measuredSeries) {
                add(ChartSeries("Measured airflow", points, tq.violet, showLine = true, showPoints = false))
            }
            for ((_, points) in airflowPlot.estimatedSeries) {
                add(ChartSeries("Estimated airflow", points, tq.chartRed, showLine = true, showPoints = false))
            }
        }
    }

    LineChart(
        series = series,
        title = "Airflow",
        xAxisLabel = "RPM",
        yAxisLabel = "g/sec",
    )
}

@Composable
private fun OpenLoopAfrCorrectionChart(correction: OpenLoopMlhfmCorrection) {
    val tq = TqTheme.colors
    val mean = remember { Mean() }

    val rawPoints = remember(correction) {
        correction.correctionsAfrMap.flatMap { (voltage, values) ->
            values.filter { !it.isNaN() }.map { voltage to it }
        }
    }
    val meanLine = remember(correction) {
        correction.meanAfrMap.filter { !it.value.isNaN() }.map { (voltage, value) -> voltage to value }
    }
    val modeLine = remember(correction) {
        correction.modeAfrMap.mapNotNull { (voltage, modes) ->
            if (modes.isEmpty()) null
            else voltage to mean.evaluate(modes, 0, modes.size)
        }
    }
    val correctedLine = remember(correction) {
        correction.correctedAfrMap.filter { !it.value.isNaN() }.map { (voltage, value) -> voltage to value }
    }

    val series = listOf(
        ChartSeries("AFR Corrections %", rawPoints, tq.violet, showLine = false, showPoints = true),
        ChartSeries("Final AFR Correction %", correctedLine, tq.chartRed, showLine = true, showPoints = false),
        ChartSeries("Mean AFR Correction %", meanLine, tq.chartGreen, showLine = true, showPoints = false),
        ChartSeries("Mode AFR Correction %", modeLine, tq.chart[6], showLine = true, showPoints = false),
    )

    ScatterPlot(
        series = series,
        title = "AFR Correction %",
        xAxisLabel = "Voltage",
        yAxisLabel = "Correction %",
    )
}

@Composable
private fun OpenLoopFilterDialog(
    initial: OpenLoopFilterSettings,
    onDismiss: () -> Unit,
    onApply: (OpenLoopFilterSettings) -> String?,
) {
    var minTps by remember(initial) { mutableStateOf(initial.minThrottleAngle.toString()) }
    var minRpm by remember(initial) { mutableStateOf(initial.minRpm.toString()) }
    var minMe7Pts by remember(initial) { mutableStateOf(initial.minMe7Points.toString()) }
    var minAfrPts by remember(initial) { mutableStateOf(initial.minAfrPoints.toString()) }
    var maxAfr by remember(initial) { mutableStateOf(initial.maxAfr.toString()) }
    var fuelInjSize by remember(initial) { mutableStateOf(initial.fuelInjectorSize.toString()) }
    var fuelDensity by remember(initial) { mutableStateOf(initial.gasolineGramsPerCubicCentimeter.toString()) }
    var numInjectors by remember(initial) { mutableStateOf(initial.numFuelInjectors.toString()) }
    var stoichAfrText by remember(initial) { mutableStateOf(initial.stoichAfr.toString()) }
    var transportLagText by remember(initial) { mutableStateOf(initial.transportLagMs.toString()) }
    var mlofsText by remember(initial) { mutableStateOf(initial.mlofsKgH.toString()) }
    var tvubText by remember(initial) { mutableStateOf(initial.tvubDeadTimeMs.toString()) }
    var widebandMe75 by remember(initial) { mutableStateOf(initial.widebandMe75Mode) }
    var cleanBinning by remember(initial) { mutableStateOf(initial.cleanBinning) }
    var saveError by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Configure Open Loop Filter") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
            ) {
                ParameterField(
                    value = minTps, onValueChange = { minTps = it },
                    label = "Minimum Throttle Angle",
                    tooltip = "Minimum throttle plate opening angle (%) to include a sample. Use your WOT threshold (e.g. 80%) to isolate full-load data.",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-tps"),
                )
                ParameterField(
                    value = minRpm, onValueChange = { minRpm = it },
                    label = "Minimum RPM",
                    tooltip = "Minimum engine speed (RPM) to include a sample. Excludes idle and low-speed data that would skew the MLHFM correction.",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-rpm"),
                )
                ParameterField(
                    value = minMe7Pts, onValueChange = { minMe7Pts = it },
                    label = "Minimum ME7 Points",
                    tooltip = "Minimum number of ME7 log samples required per MLHFM voltage bin before a correction is computed. Increase to reduce noise from sparse bins.",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-me7pts"),
                )
                ParameterField(
                    value = minAfrPts, onValueChange = { minAfrPts = it },
                    label = "Minimum AFR Points",
                    tooltip = "Minimum number of wideband AFR samples required per bin. Bins with fewer points are excluded to avoid corrections based on sparse data.",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-afrpts"),
                )
                ParameterField(
                    value = maxAfr, onValueChange = { maxAfr = it },
                    label = "Maximum AFR",
                    tooltip = "AFR readings above this value are excluded as lean spikes or wideband errors. Typical WOT target is 11–13 AFR so values above ~15 are usually invalid.",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-maxafr"),
                )
                ParameterField(
                    value = fuelInjSize, onValueChange = { fuelInjSize = it },
                    label = "Fuel Injector Size (cc/m)",
                    tooltip = "Static injector flow rate (cc/min) at rated pressure. Used together with fuel density to convert injector pulse width into a fuel mass estimate.",
                    modifier = Modifier.fillMaxWidth(),
                )
                ParameterField(
                    value = fuelDensity, onValueChange = { fuelDensity = it },
                    label = "Fuel Density (g/cc)",
                    tooltip = "Mass of fuel per cc (g/cc). Pump gasoline ≈ 0.745 g/cc. Used to convert volumetric injector flow into mass flow for the MLHFM correction.",
                    modifier = Modifier.fillMaxWidth(),
                )
                ParameterField(
                    value = numInjectors, onValueChange = { numInjectors = it },
                    label = "Fuel Injectors",
                    tooltip = "Number of fuel injectors. Typically 4 for inline-4, 5 for inline-5, or 6 for V6 (e.g. S4/RS4 2.7T).",
                    modifier = Modifier.fillMaxWidth(),
                )
                ParameterField(
                    value = stoichAfrText, onValueChange = { stoichAfrText = it },
                    label = "Stoich AFR (14.7 Gas / 9.77 E85)",
                    tooltip = "Stoichiometric AFR used to convert external wideband AFR to lambda (14.7 for gasoline, 9.765 for E85).",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-stoich"),
                )
                ParameterField(
                    value = transportLagText, onValueChange = { transportLagText = it },
                    label = "Wideband Transport Lag (ms)",
                    tooltip = "Exhaust transport delay between cylinder combustion and wideband sensor reading (0 = off, typically 150–250 ms).",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-lag"),
                )
                ParameterField(
                    value = mlofsText, onValueChange = { mlofsText = it },
                    label = "MLOFS Offset (kg/h)",
                    tooltip = "HFM5 zero-flow offset (0 when XDF already subtracts 200; 200 for raw 0.1*X XDFs).",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-mlofs"),
                )
                ParameterField(
                    value = tvubText, onValueChange = { tvubText = it },
                    label = "Injector Dead Time TVUB (ms)",
                    tooltip = "Dead time subtracted from logged injector pulse width ti_b1 when estimating fuel-based airflow.",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-tvub"),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = widebandMe75,
                        onCheckedChange = { widebandMe75 = it },
                        modifier = Modifier.testTag("ol-filter-wideband-me75"),
                    )
                    Text("Wideband ME7.5 mode (allow B_lr=1 WOT with lamsoni_w)", style = MaterialTheme.typography.bodySmall)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = cleanBinning,
                        onCheckedChange = { cleanBinning = it },
                        modifier = Modifier.testTag("ol-filter-clean-binning"),
                    )
                    Text("Nearest-bin median estimator (no double-binning)", style = MaterialTheme.typography.bodySmall)
                }
            }
            // Below what scrolls, so it is seen wherever the dialog is.
            saveError?.let {
                Text(
                    it,
                    style = TqTheme.typography.bodySmall,
                    color = TqTheme.colors.bad,
                    modifier = Modifier.testTag("ol-filter-save-error"),
                )
            }
            }
        },
        confirmButton = {
            TextButton(modifier = Modifier.testTag("ol-filter-apply"), onClick = {
                val tps = minTps.parseDecimalOrNull()?.takeIf { it in 0.0..100.0 } ?: return@TextButton
                val rpm = minRpm.parseDecimalOrNull()?.takeIf { it >= 0.0 } ?: return@TextButton
                val me7Pts = minMe7Pts.toIntOrNull()?.takeIf { it > 0 } ?: return@TextButton
                val afrPts = minAfrPts.toIntOrNull()?.takeIf { it > 0 } ?: return@TextButton
                val afrMax = maxAfr.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@TextButton
                val injSize = fuelInjSize.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@TextButton
                val density = fuelDensity.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@TextButton
                val nInj = numInjectors.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@TextButton
                val stoich = stoichAfrText.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@TextButton
                val lag = transportLagText.parseDecimalOrNull()?.takeIf { it >= 0.0 } ?: return@TextButton
                val mlofs = mlofsText.parseDecimalOrNull()?.takeIf { it >= 0.0 } ?: return@TextButton
                val tvub = tvubText.parseDecimalOrNull()?.takeIf { it >= 0.0 } ?: return@TextButton
                saveError = onApply(
                    OpenLoopFilterSettings(
                        minThrottleAngle = tps,
                        minRpm = rpm,
                        minMe7Points = me7Pts,
                        minAfrPoints = afrPts,
                        maxAfr = afrMax,
                        fuelInjectorSize = injSize,
                        gasolineGramsPerCubicCentimeter = density,
                        numFuelInjectors = nInj,
                        stoichAfr = stoich,
                        transportLagMs = lag,
                        mlofsKgH = mlofs,
                        widebandMe75Mode = widebandMe75,
                        cleanBinning = cleanBinning,
                        tvubDeadTimeMs = tvub,
                    ),
                )
            }) { Text("OK") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
