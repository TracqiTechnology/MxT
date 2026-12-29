package ui.screens.maf

import androidx.compose.foundation.layout.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import data.project.revLabel
import di.rememberAppProjectRepository
import di.rememberMafViewModel
import domain.math.map.Map3d
import domain.model.openloopfueling.align.LogPairKey
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.*
import ui.components.tq.Plate
import ui.components.tq.PlateVariant
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqSegmented
import ui.components.tq.TqTableCell
import ui.components.tq.TqTableHeaderCell
import ui.components.tq.TqTableRowDivider
import ui.components.tq.TqViewPills
import ui.navigation.CarSection
import ui.navigation.LocalNavigationState
import ui.screens.fueling.MafHousingPlate
import ui.screens.fueling.MlhfmChartAndTables
import ui.screens.fueling.PolynomialFitBandControls
import ui.screens.fueling.mlhfmSeries
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogs
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.TqTheme
import ui.theme.chartGreen
import ui.theme.chartRed
import java.util.Locale
import kotlin.math.abs

private val VIEWS = listOf("MLHFM", "Correction", "Logs")
private val KFKHFM_HEIGHT = 390.dp

private fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

/** The MAF page: MLHFM from both loops' logs, KFKHFM and the two airflow limits, written together. */
@Composable
fun MafScreen(
    initialTab: Int = 0,
    initialCorrectionSubTab: Int = 0,
    initialLogSubTab: Int = 0,
    autoFitDegree: Int? = null,
    viewModel: MafViewModel? = null,
) {
    val vm = viewModel ?: rememberMafViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()

    var closedFilter by remember { mutableStateOf(false) }
    var openFilter by remember { mutableStateOf(false) }
    var correctionView by remember(initialCorrectionSubTab) { mutableStateOf(initialCorrectionSubTab.coerceIn(0, 2)) }
    var logView by remember(initialLogSubTab) { mutableStateOf(initialLogSubTab.coerceIn(0, 3)) }
    var alignmentPair by remember { mutableStateOf<LogPairKey?>(null) }

    LaunchedEffect(vm, initialTab) {
        if (initialTab != 0) vm.selectTab(initialTab)
    }
    LaunchedEffect(state.writeOutcome) {
        if (state.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccessWriteOutcome()
        }
    }
    var autoFitDone by remember(autoFitDegree) { mutableStateOf(false) }
    LaunchedEffect(autoFitDegree, state.correction != null) {
        if (autoFitDegree != null && !autoFitDone && state.correction != null) {
            autoFitDone = true
            vm.applyAutoFit(autoFitDegree)
        }
    }

    val openCar by rememberAppProjectRepository().openCar.collectAsState()
    val draftFuelDiffers = openCar?.let { rememberMafDraftFuelDiffers(it.id) } ?: false
    val me7Logs = rememberToolLogs(LogTool.MAF, draftFuelDiffers)
    val afrLogs = rememberToolLogs(LogTool.OPEN_LOOP_AFR)
    LaunchedEffect(me7Logs?.signature, state.hasMap, state.housing, state.startingMlhfm != null) {
        val logs = me7Logs ?: return@LaunchedEffect
        vm.onLogsChanged(logs.signature, logs.logs, logs.label)
    }
    LaunchedEffect(afrLogs?.signature) {
        val logs = afrLogs ?: return@LaunchedEffect
        vm.onAfrLogsChanged(logs.signature, logs.files)
    }

    val changed = remember(state) { vm.changedMaps(state) }
    val names = changed.map { (definition, _) ->
        when (definition) {
            state.nativeMlhfm?.first -> "MLHFM"
            state.tables.kfkhfm?.first -> "KFKHFM"
            state.tables.kfmldmx?.first -> "KFMLDMX"
            else -> "MLMAX"
        }
    }
    val bandReason = when {
        !state.binLoaded -> "Load a BIN file to write."
        state.mapError != null -> state.mapError
        !state.hasMap -> "MLHFM is not in this definition"
        else -> null
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Stationary header (#370): controls never share a row with transient loading indicators.
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TqViewPills(
                    views = VIEWS.indices.toList(),
                    selected = state.selectedTab.coerceIn(0, VIEWS.lastIndex),
                    onSelect = vm::selectTab,
                    label = { VIEWS[it] },
                    // Only the correction waits for a map; the picked logs can always be looked at.
                    enabled = { it != 1 || state.hasMap },
                    optionTag = { "maf-tab-$it" },
                )
                // In the header row, so that a definition with fewer maps does not push the tables off a short window.
                Text(
                    state.missingMaps.orEmpty(),
                    style = TqTheme.typography.bodySmall,
                    color = TqTheme.colors.text3,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(horizontal = 12.dp)
                        .then(if (state.missingMaps != null) Modifier.testTag("maf-missing-maps") else Modifier),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TqOutlineButton(
                        "Closed loop filter", { closedFilter = true },
                        Modifier.testTag("cl-configure-filter"), size = TqButtonSize.SMALL,
                    )
                    TqOutlineButton(
                        "Open loop filter", { openFilter = true },
                        Modifier.testTag("ol-configure-filter"), size = TqButtonSize.SMALL,
                    )
                }
            }
            me7Logs?.let { SourceBar("ME7", it, it.files.map { file -> file.name }, "maf-log-file") }
            afrLogs?.let { SourceBar("Zeitronix", it, it.files.map { file -> file.name }, "maf-afr-log-file") }
            LogCounts(me7Logs, state.logsOfAnotherHousing)
            Box(modifier = Modifier.fillMaxWidth().height(4.dp)) {
                val progress = state.loadProgress
                if (progress != null && progress.total > 0) {
                    LinearProgressIndicator(
                        progress = { (progress.loaded.toFloat() / progress.total.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxSize(),
                    )
                } else if (state.readingLogs || state.calculating) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxSize())
                }
            }
        }

        PageWithWriteBand(
            modifier = Modifier.weight(1f),
            band = {
                WriteBand(
                    title = names.joinToString(" · ").ifEmpty { "MLHFM" } +
                        (state.startingMlhfm?.let { state.housing.onCarMm?.let { " · " + state.housing.label(it) } } ?: ""),
                    what = if (names.size > 1) "${names.size} maps" else names.firstOrNull() ?: "MLHFM",
                    target = writeTarget,
                    onWrite = { vm.write(writeTarget) },
                    enabled = bandReason == null && changed.isNotEmpty(),
                    pending = state.rereadPending || (state.startingMlhfm == null &&
                        (state.readingLogs || state.calculating || me7Logs?.readingFiles == true)),
                    reason = bandReason ?: state.writeRefusal,
                    status = state.writeOutcome.toWriteStatus(),
                    modifier = Modifier.testTag("maf-write-band"),
                )
            },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Notice(state.logProblem, "cl-log-problem")
                Notice(state.openLoopProblem.takeIf { state.widebandLogs.isNotEmpty() || state.me7Logs.any { log -> log.hasOwnWideband } }, "ol-log-problem")
                Notice(state.afrProblem, "ol-afr-log-problem")
                Notice(state.skippedNote, "cl-skipped-logs", bad = false)
                Notice(state.fitError, "maf-fit-error")

                when (state.selectedTab) {
                    0 -> MlhfmView(state, me7Logs, vm)
                    1 -> CorrectionView(state, correctionView) { correctionView = it }
                    else -> LogsView(
                        state, me7Logs, logView, { logView = it }, alignmentPair,
                        onSelectPair = { alignmentPair = it }, onOffset = vm::setManualOffset,
                    )
                }
            }
        }
    }

    if (closedFilter) {
        ClosedLoopFilterDialog(
            initialSettings = state.closedSettings,
            detectedMlofs = state.detectedMlofsKgH,
            onDismiss = { closedFilter = false },
            onApply = { vm.saveClosedLoopSettings(it); closedFilter = false },
        )
    }
    if (openFilter) {
        OpenLoopFilterDialog(
            initial = state.openSettings,
            onDismiss = { openFilter = false },
            onApply = { updated -> vm.saveOpenLoopSettings(updated).also { error -> if (error == null) openFilter = false } },
        )
    }
}

/** What the log selection leaves out that the bars do not say. */
@Composable
private fun LogCounts(logs: ToolLogs?, ofAnotherHousing: Int) {
    val counts = listOfNotNull(
        logs?.tickedInOne?.takeIf { it > 0 }?.let { "$it ticked for only one of closed and open loop" },
        ofAnotherHousing.takeIf { it > 0 }?.let { "$it from another MAF housing" },
    )
    if (counts.isEmpty()) return
    Text(
        counts.joinToString(" · "),
        style = TqTheme.typography.bodySmall,
        color = TqTheme.colors.text3,
        modifier = Modifier.testTag("maf-log-counts"),
    )
}

@Composable
private fun Notice(text: String?, tag: String, bad: Boolean = true) {
    if (text == null) return
    Plate(variant = PlateVariant.Amber, modifier = Modifier.fillMaxWidth()) {
        Text(
            text,
            style = TqTheme.typography.bodySmall,
            color = if (bad) TqTheme.colors.bad else TqTheme.colors.text,
            modifier = Modifier.testTag(tag),
        )
    }
}

@Composable
private fun Empty(text: String) {
    Plate(modifier = Modifier.fillMaxWidth()) {
        Text(text, style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text2)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MlhfmView(state: MafUiState, logs: ToolLogs?, vm: MafViewModel) {
    val tq = TqTheme.colors
    val nav = LocalNavigationState.current
    if (state.mapError != null) {
        Notice(state.mapError, "maf-map-error")
        return
    }
    val file = state.mlhfmPair?.second
    val shown = state.shownMlhfm
    if (file == null || shown == null) {
        Plate(variant = PlateVariant.Amber, modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("MLHFM is not in this definition", style = TqTheme.typography.bodyMedium, color = tq.text)
                TqOutlineButton("Open Setup", { nav?.openCarSection(CarSection.Setup) }, size = TqButtonSize.SMALL)
            }
        }
        return
    }
    if (logs != null && logs.logs.isEmpty() && state.startingMlhfm == null) Empty(logs.label)

    val correction = state.correction
    val series = remember(file, correction, state.startingMlhfm, state.housing, state.activeRevisionLabel, tq) {
        mlhfmSeries(
            tq, state.activeRevisionLabel, file,
            starting = state.startingMlhfm,
            startingLabel = state.housing.onCarMm?.let(state.housing::label),
            corrected = correction?.correctedMlhfm,
            fitted = correction?.fitMlhfm,
        )
    }
    MlhfmChartAndTables(
        series = series,
        original = file,
        calculated = shown,
        onEdited = vm::editMlhfm,
        onMapPasted = vm::pasteMlhfm,
        onReset = if (state.editedMlhfm != null || state.isFitted) vm::resetEditedMlhfm else null,
    )

    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CorrectionCard(state, vm, Modifier.weight(1f).widthIn(min = 360.dp))
        LimitsCard(state, Modifier.weight(1f).widthIn(min = 360.dp))
    }

    KfkhfmPlate(state, vm)

    MafHousingPlate(
        state.housing,
        onInFile = vm::setHousingInFile,
        onOnCar = vm::setHousingOnCar,
        onRetry = vm::retryHousingSave,
    )
}

@Composable
private fun CardRow(label: String, value: String, tag: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text2, modifier = Modifier.weight(1f))
        Text(value, style = TqTheme.typography.monoNumbers, color = TqTheme.colors.text, modifier = Modifier.testTag(tag))
    }
}

private fun percent(value: Double?) = value?.let { String.format(Locale.ROOT, "%+.1f %%", it) } ?: "—"

private fun kgH(value: Double) = String.format(Locale.ROOT, "%.0f", value)

@Composable
private fun CorrectionCard(state: MafUiState, vm: MafViewModel, modifier: Modifier) {
    Plate(modifier = modifier.testTag("maf-correction")) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Correction", style = TqTheme.typography.titleMedium, color = TqTheme.colors.text)
            CardRow("Closed loop", percent(state.correction?.closedPercent), "maf-closed-percent")
            CardRow(
                "Open loop",
                if (state.me7Logs.isNotEmpty() && !state.hasWideband) "No wideband" else percent(state.correction?.openPercent),
                "maf-open-percent",
            )
            PolynomialFitBandControls(
                prefix = "maf",
                degreeText = state.polynomialDegreeText,
                enforceMonotone = state.enforceMonotone,
                fitEnabled = state.correction != null && state.startingMlhfm == null,
                onDegreeChange = vm::updatePolynomialDegreeText,
                onStepDegree = vm::stepPolynomialDegree,
                onMonotoneChange = vm::setEnforceMonotone,
                onFit = vm::fitPolynomial,
            )
        }
    }
}

@Composable
private fun LimitsCard(state: MafUiState, modifier: Modifier) {
    val proposal = state.proposal
    val kfmldmx = state.tables.kfmldmx?.second
    val mlmax = state.tables.mlmax?.second?.zAxis?.get(0)?.get(0)
    Plate(modifier = modifier.testTag("maf-limits")) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("MAF limits", style = TqTheme.typography.titleMedium, color = TqTheme.colors.text)
            CardRow(
                "Highest airflow logged",
                proposal.highestAirflow?.let { "${kgH(it)} kg/h" } ?: "—",
                "maf-highest-airflow",
            )
            val lifted = proposal.liftedCells(kfmldmx)
            CardRow(
                "KFMLDMX",
                when {
                    kfmldmx == null -> "Not in this definition"
                    proposal.kfmldmx == null -> "—"
                    lifted == 0 -> "Clear"
                    lifted == 1 -> "1 cell lifted"
                    else -> "$lifted cells lifted"
                },
                "maf-kfmldmx",
            )
            val lifts = proposal.mlmax?.zAxis?.get(0)?.get(0)?.takeIf { mlmax != null && abs(it - mlmax) > 1e-9 }
            CardRow(
                "MLMAX",
                when {
                    mlmax == null -> "Not in this definition"
                    lifts != null -> "${kgH(mlmax)} → ${kgH(lifts)} kg/h"
                    else -> "${kgH(mlmax)} kg/h"
                },
                "maf-mlmax",
            )
        }
    }
}

private fun differs(a: Map3d, b: Map3d, row: Int, column: Int): Boolean {
    val before = a.zAxis.getOrNull(row)?.getOrNull(column) ?: return false
    val after = b.zAxis.getOrNull(row)?.getOrNull(column) ?: return false
    return abs(after - before) > 1e-6
}

@Composable
private fun KfkhfmPlate(state: MafUiState, vm: MafViewModel) {
    val file = state.tables.kfkhfm?.second ?: return
    val shown = state.shownKfkhfm ?: return
    Plate(modifier = Modifier.fillMaxWidth().testTag("maf-kfkhfm")) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth().height(28.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "KFKHFM · factor",
                    style = TqTheme.typography.titleMedium,
                    color = TqTheme.colors.text,
                    modifier = Modifier.weight(1f),
                )
                val edits = state.kfkhfmEdits
                if (edits != null) {
                    TypedCellActions(edits.count, "kfkhfm", vm::resetKfkhfm)
                } else {
                    Text(
                        if (state.proposal.kfkhfm?.let { it != file } == true) "Proposed" else "In ${state.activeRevisionLabel}",
                        style = TqTheme.typography.dataSmall,
                        color = TqTheme.colors.text3,
                        modifier = Modifier.testTag("kfkhfm-note"),
                    )
                }
            }
            Box(Modifier.fillMaxWidth().height(KFKHFM_HEIGHT)) {
                MapTable(
                    map = shown,
                    editable = true,
                    onMapChanged = vm::editKfkhfm,
                    testTagPrefix = "kfkhfm",
                    decimals = 3,
                    ringed = { r, c -> differs(file, shown, r, c) },
                    typed = state.kfkhfmEdits?.let { it::isTyped },
                )
            }
        }
    }
}

@Composable
private fun CorrectionView(state: MafUiState, view: Int, onView: (Int) -> Unit) {
    val correction = state.correction
    if (correction == null) {
        Empty("No correction data available.")
        return
    }
    val labels = listOf("Closed loop", "dMAFv/dt", "Open loop")
    Plate(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            TqSegmented(
                options = labels.indices.toList(),
                selected = view,
                onSelect = onView,
                label = { labels[it] },
                optionTag = { "maf-correction-view-$it" },
            )
            Box(Modifier.fillMaxWidth().height(460.dp)) {
                val closed = correction.closed
                val open = correction.open
                when {
                    view == 0 && closed != null -> AfrCorrectionChart(closed)
                    view == 1 && closed != null -> DerivativeChart(closed)
                    view == 2 && open != null -> OpenLoopAfrCorrectionChart(open)
                    else -> Text("No correction data available.", style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text2)
                }
            }
        }
    }
}

@Composable
private fun LogsView(
    state: MafUiState,
    logs: ToolLogs?,
    view: Int,
    onView: (Int) -> Unit,
    alignmentPair: LogPairKey?,
    onSelectPair: (LogPairKey) -> Unit,
    onOffset: (LogPairKey, Double?) -> Unit,
) {
    val tq = TqTheme.colors
    Plate(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Loaded logs", style = TqTheme.typography.titleMedium, color = tq.text)
            val picked = logs?.logs.orEmpty()
            if (picked.isEmpty()) {
                Text(logs?.label ?: "No logs yet", style = TqTheme.typography.bodyMedium, color = tq.text2)
            } else {
                Row(modifier = Modifier.fillMaxWidth()) {
                    TqTableHeaderCell("Revision", modifier = Modifier.width(128.dp))
                    TqTableHeaderCell("File", modifier = Modifier.weight(1f))
                    TqTableHeaderCell("Duration", modifier = Modifier.width(128.dp), numeric = true)
                    TqTableHeaderCell("Rows", modifier = Modifier.width(96.dp), numeric = true)
                }
                TqTableRowDivider()
                picked.forEach { log ->
                    LogSummaryRow(log)
                    TqTableRowDivider()
                }
            }
            LogMatches(state.matches) { key ->
                onSelectPair(key)
                onView(2)
            }
        }
    }

    val labels = listOf("Fueling", "Airflow", "Alignment", "Derivative")
    TqSegmented(
        options = labels.indices.toList(),
        selected = view,
        onSelect = onView,
        label = { labels[it] },
        optionTag = { "ol-log-tab-$it" },
    )
    if (view == 2) {
        MafAlignmentTab(state = state, selected = alignmentPair, onSelect = onSelectPair, onOffset = onOffset, logs = {})
        return
    }
    val derivative = remember(state.derivativePlot, tq) {
        val plot = state.derivativePlot
        if (plot.excludedPoints.isEmpty() && plot.includedPoints.isEmpty()) emptyList()
        else listOf(
            ChartSeries("Excluded Sample", plot.excludedPoints, tq.chartRed, showLine = false, showPoints = true),
            ChartSeries("Included Sample", plot.includedPoints, tq.chartGreen, showLine = false, showPoints = true),
        )
    }
    Plate(modifier = Modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().height(400.dp)) {
            when (view) {
                0 -> FuelingChart(state.fuelingPlot)
                1 -> AirflowChart(state.airflowPlot)
                else -> ScatterPlot(series = derivative, title = "Derivative", xAxisLabel = "MAF Voltage", yAxisLabel = "dMAFv/dt")
            }
        }
    }
}
