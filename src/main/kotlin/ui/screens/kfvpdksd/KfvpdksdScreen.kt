package ui.screens.kfvpdksd

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import di.rememberKfvpdksdViewModel
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.ChartSeries
import ui.components.LabelledCheckbox
import ui.components.LineChart
import ui.components.MapPickerDialog
import ui.components.MapTable
import ui.components.OriginalAndCalculated
import ui.components.PageWithWriteBand
import ui.components.SharedAxisConfirmationText
import ui.components.WriteBand
import ui.components.WriteStatusLine
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqEmptyState
import ui.components.tq.TqPillField
import ui.components.tq.tqFocusRing
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqViewPills
import ui.navigation.CarSection
import ui.navigation.LocalNavigationState
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.MxtDimens
import ui.theme.TqTheme
import ui.theme.chartBlue
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.abs

private enum class ThrottlePill { CHART, PRIMARY, SIBLING }

private fun mapPanelTableHeight(rowCount: Int): Dp =
    (rowCount * 24 + 88).coerceIn(180, 420).dp

private fun cellDiffers(original: Map3d?, calculated: Map3d?, row: Int, col: Int): Boolean {
    if (original == null || calculated == null) return false
    val a = original.zAxis.getOrNull(row)?.getOrNull(col) ?: return false
    val b = calculated.zAxis.getOrNull(row)?.getOrNull(col) ?: return false
    if (!a.isFinite() || !b.isFinite()) return false
    return abs(a - b) > 1e-6
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun KfvpdksdScreen(viewModel: KfvpdksdViewModel? = null) {
    val vm = viewModel ?: rememberKfvpdksdViewModel()
    val state by vm.uiState.collectAsState()
    val tq = TqTheme.colors
    val navState = LocalNavigationState.current

    var showMapPicker by remember { mutableStateOf(false) }

    // The picked map's own short name (KFVPDKSE may be picked), so the two map pills never read the same.
    val primaryLabel = state.kfvpdksdMapName?.takeIf { it.startsWith("KFVPDK") } ?: state.mapLabel
    val siblingLabel = state.siblingPair?.first?.tableName
    val pills = remember(siblingLabel != null) {
        if (siblingLabel != null) ThrottlePill.entries.toList() else listOf(ThrottlePill.CHART, ThrottlePill.PRIMARY)
    }
    var selectedPill by remember { mutableStateOf(ThrottlePill.CHART) }
    if (selectedPill !in pills) selectedPill = ThrottlePill.CHART

    val toolLogs = rememberToolLogs(LogTool.KFVPDKSD)
    val writeTarget = rememberWriteTarget()

    // Reads the open car's chosen logs whenever the choice changes and the map they are matched to is known.
    LaunchedEffect(vm, toolLogs?.signature, state.kfvpdksdConfigured) {
        val logs = toolLogs ?: return@LaunchedEffect
        if (!state.kfvpdksdConfigured || logs.logs.isEmpty()) {
            vm.clearLogs()
        } else {
            vm.loadLogFiles(logs.files, logs.label)
        }
    }

    // Drive write-success toast auto-dismiss on Compose's frame clock for deterministic UI tests.
    LaunchedEffect(state.writeOutcome) {
        if (state.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccessWriteOutcome()
        }
    }

    val writeStatus = when (val outcome = state.writeOutcome) {
        null -> BinWriteStatus.Idle
        is BinWriteOutcome.Success -> BinWriteStatus.Success
        is BinWriteOutcome.Error -> BinWriteStatus.Error(outcome.message)
    }

    val chartSeries = remember(state.boostChartPoints, state.withinChartPoints, state.windowSeconds, tq.violet, tq.chartBlue) {
        fun series(name: String, points: List<Pair<Double, Double>>, color: Color) =
            ChartSeries(name = name, points = points, color = color, showLine = true, showPoints = true, showGaps = true)
        listOfNotNull(
            state.boostChartPoints.takeIf { it.isNotEmpty() }?.let { series("Holds", it, tq.violet) },
            state.withinChartPoints.takeIf { it.isNotEmpty() }
                ?.let { series("Within ${DecimalFormat("0.##", DecimalFormatSymbols(Locale.ROOT)).format(state.windowSeconds)} s", it, tq.chartBlue) },
        )
    }

    // Map picker dialog
    if (showMapPicker) {
        MapPickerDialog(
            title = "Select ${state.mapLabel} Map",
            tableDefinitions = state.tableDefinitions,
            initialValue = state.kfvpdksdPair?.first,
            onSelected = { vm.selectKfvpdksdMap(it) },
            onDismiss = { showMapPicker = false }
        )
    }

    // Write confirmation dialog. The rescaled ratio axis is shared with KFVPDKSE, which is rewritten with it.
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

    // The band names the maps the write changes.
    val bandTitle = state.changedMaps.takeIf { it.isNotEmpty() }?.joinToString(" · ")
        ?: if (siblingLabel != null) "$primaryLabel · $siblingLabel" else primaryLabel
    val bandWhat = when {
        state.writesWindowOnly -> "the window"
        state.changedMaps.size > 1 -> "${state.changedMaps.size} maps"
        else -> state.changedMaps.singleOrNull() ?: primaryLabel
    }
    // What each map is for, where there are two maps for two jobs.
    val primaryTitle = when {
        state.windowText != null -> "$primaryLabel · dynamic"
        siblingLabel == null && primaryLabel.equals("KFVPDKSE", ignoreCase = true) -> "$primaryLabel · steady"
        else -> primaryLabel
    }
    // Without logs the page says so itself; the band only adds a refusal that no log would lift (MED9).
    val noLogs = state.kfvpdksdConfigured && !state.isLoading && !state.hasLogs &&
        (toolLogs == null || (toolLogs.logs.isEmpty() && !toolLogs.readingFiles))
    val bandReason = when {
        !state.kfvpdksdConfigured -> null
        noLogs -> state.problem
        else -> state.writeBlockedReason
    }
    // The band drops its options while it shows a refusal: "Select Map" then sits in the top bar.
    val bandShowsSelectMap = bandReason.isNullOrBlank() && writeTarget.isWritable

    PageWithWriteBand(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp),
        band = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (writeStatus != BinWriteStatus.Idle) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        WriteStatusLine(
                            status = writeStatus,
                            modifier = Modifier.testTag("kfvpdksd-write-status"),
                        )
                    }
                }
                WriteBand(
                    title = bandTitle,
                    what = bandWhat,
                    target = writeTarget,
                    enabled = state.canWrite,
                    idle = state.kfvpdksdConfigured && state.binLoaded && state.problem == null &&
                        !state.hasResult,
                    writeRefused = !state.kfvpdksdConfigured,
                    pending = state.binReading || state.isLoading || toolLogs?.readingFiles == true,
                    reason = bandReason,
                    status = null,
                    onWrite = { vm.requestWrite(writeTarget) },
                    modifier = Modifier.testTag("kfvpdksd-write-band"),
                    controls = {
                        state.lowestRowNote?.let {
                            Text(
                                text = it,
                                style = TqTheme.typography.bodySmall,
                                color = tq.text2,
                                modifier = Modifier.testTag("kfvpdksd-lowest-row"),
                            )
                        }
                    },
                    options = {
                        if (state.kfvpdksdConfigured) {
                            TqOutlineButton(
                                text = "Select Map",
                                onClick = { showMapPicker = true },
                                size = TqButtonSize.MEDIUM,
                                modifier = Modifier.testTag("kfvpdksd-band-select-map"),
                            )
                        }
                    },
                )
            }
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ── Top bar: pills + logs bar + Select map ────────────────────
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                TqViewPills(
                    views = pills,
                    selected = selectedPill,
                    onSelect = { selectedPill = it },
                    label = {
                        when (it) {
                            ThrottlePill.CHART -> "Boost Chart"
                            ThrottlePill.PRIMARY -> primaryLabel
                            ThrottlePill.SIBLING -> siblingLabel.orEmpty()
                        }
                    },
                    optionTag = { "kfvpdksd-pill-${it.name.lowercase()}" },
                    modifier = Modifier.testTag("kfvpdksd-view-pills"),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    toolLogs?.let { ToolLogsBar(it) }
                    if (state.kfvpdksdConfigured && !bandShowsSelectMap) {
                        TqOutlineButton(
                            text = "Select Map",
                            onClick = { showMapPicker = true },
                            size = TqButtonSize.SMALL,
                            modifier = Modifier.testTag("kfvpdksd-select-map"),
                        )
                    }
                }
            }

            if (state.isLoading) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = "Loading logs...",
                        style = TqTheme.typography.bodySmall,
                        color = tq.text2,
                    )
                    LinearProgressIndicator(
                        progress = { state.loadProgress },
                        modifier = Modifier.width(240.dp).height(4.dp),
                    )
                }
            }

            // ── Unconfigured map empty state ──────────────────────────────
            if (!state.kfvpdksdConfigured) {
                Plate(
                    modifier = Modifier.fillMaxWidth().testTag("kfvpdksd-missing-map"),
                    contentPadding = PaddingValues(24.dp),
                ) {
                    Text(
                        text = "${state.mapLabel} is not in this definition",
                        style = TqTheme.typography.titleMedium,
                        color = tq.text,
                    )
                    Spacer(Modifier.height(14.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TqPrimaryButton(
                            text = "Open Setup",
                            onClick = { navState?.openCarSection(CarSection.Setup) },
                            size = TqButtonSize.MEDIUM,
                            modifier = Modifier.testTag("kfvpdksd-open-setup"),
                        )
                        TqOutlineButton(
                            text = "Select Map",
                            onClick = { showMapPicker = true },
                            size = TqButtonSize.MEDIUM,
                            modifier = Modifier.testTag("kfvpdksd-empty-select-map"),
                        )
                    }
                }
                return@Column
            }

            // ── Controls strip ────────────────────────────────────────────
            if (state.hasWgdcChannel || state.isPspvdkugMissingFromDefinition || state.hasResult) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    if (state.hasWgdcChannel) {
                        LabelledCheckbox(
                            label = "Base-spring only (WGDC ≤ 5%)",
                            checked = state.filterBaseSpringWgdc,
                            onChange = vm::setFilterBaseSpringWgdc,
                            modifier = Modifier.testTag("kfvpdksd-filter-wgdc"),
                        )
                    }
                    if (!state.isDiagnosticRatioTable) LabelledCheckbox(
                        label = "Smooth 2-cell transition ramp (PSPVDKUG → 1.0)",
                        checked = state.smoothRamp,
                        onChange = vm::setSmoothRamp,
                        modifier = Modifier.testTag("kfvpdksd-smooth-ramp"),
                    )
                    if (state.isPspvdkugMissingFromDefinition) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "PSPVDKUG",
                                style = TqTheme.typography.labelMedium,
                                color = tq.text2,
                            )
                            TqPillField(
                                value = state.manualPspvdkugText,
                                onValueChange = vm::updateManualPspvdkug,
                                placeholder = "0.95",
                                modifier = Modifier.width(116.dp).testTag("kfvpdksd-pspvdkug-input"),
                            )
                        }
                    }
                }
            }

            // ── Notes (refusals surface once in WriteBand.reason so copy is never duplicated) ──
            state.note?.let { note ->
                Text(
                    text = note,
                    style = TqTheme.typography.bodySmall,
                    color = tq.primaryText,
                    modifier = Modifier.testTag("kfvpdksd-unsampled-note"),
                )
            }

            state.tipInNote?.let {
                Text(it, style = TqTheme.typography.bodySmall, color = tq.text2, modifier = Modifier.testTag("kfvpdksd-tip-in-note"))
            }

            state.steadyMissingNote?.let {
                Text(it, style = TqTheme.typography.bodySmall, color = tq.text2, modifier = Modifier.testTag("kfvpdksd-steady-missing"))
            }

            state.fillNote?.let { fillNote ->
                Text(
                    text = fillNote,
                    style = TqTheme.typography.bodySmall,
                    color = tq.text2,
                    modifier = Modifier.testTag("kfvpdksd-fill-note"),
                )
            }

            if (noLogs) {
                TqEmptyState(
                    title = if (toolLogs?.available?.values?.any { it.isNotEmpty() } == true) "No logs selected" else "No logs yet",
                    modifier = Modifier.testTag("kfvpdksd-no-logs"),
                )
            }

            // ── Active pill content ───────────────────────────────────────
            when (selectedPill) {
                ThrottlePill.CHART -> {
                    if (chartSeries.isNotEmpty()) {
                        Plate(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(bottom = MxtDimens.space1),
                                horizontalArrangement = Arrangement.spacedBy(MxtDimens.space2),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "Boost by RPM",
                                    style = TqTheme.typography.titleMedium,
                                    color = tq.text,
                                    modifier = Modifier.weight(1f),
                                )
                                state.windowText?.let { text ->
                                    var focused by remember { mutableStateOf(false) }
                                    if (state.isWindowInvalid) {
                                        Text(
                                            text = "0.1 to 3.0",
                                            style = TqTheme.typography.bodySmall,
                                            color = tq.coral,
                                            modifier = Modifier.testTag("kfvpdksd-window-invalid"),
                                        )
                                    }
                                    Text("Within", style = TqTheme.typography.labelMedium, color = tq.text2)
                                    TqPillField(
                                        value = text,
                                        onValueChange = vm::updateWindow,
                                        modifier = Modifier.width(96.dp)
                                            .onFocusChanged { focused = it.isFocused }
                                            .tqFocusRing(focused, tq.text)
                                            .semantics {
                                                contentDescription = "Within, seconds"
                                                if (state.isWindowInvalid) error("0.1 to 3.0")
                                            }
                                            .testTag("kfvpdksd-window-input"),
                                    )
                                    Text("s", style = TqTheme.typography.labelMedium, color = tq.text2)
                                }
                            }
                            Box(modifier = Modifier.fillMaxWidth().height(320.dp)) {
                                LineChart(
                                    series = chartSeries,
                                    xAxisLabel = "RPM",
                                    yAxisLabel = "Boost (PSI)",
                                )
                            }
                            val maxPressure = state.maxPressure
                            val chartPoints = state.boostChartPoints
                            if (maxPressure != null && chartPoints.size == maxPressure.size) {
                                Spacer(Modifier.height(12.dp))
                                Kicker("Maximum Boost by RPM (PSI)", modifier = Modifier.padding(bottom = 6.dp))
                                val boostData = remember(maxPressure, chartPoints) {
                                    val rpmAxis = chartPoints.map { it.first }.toTypedArray()
                                    val psi = maxPressure.map { it * 0.0145038 }.toTypedArray()
                                    Map3d(rpmAxis, arrayOf(0.0), arrayOf(psi))
                                }
                                MapTable(
                                    map = boostData,
                                    editable = false,
                                    modifier = Modifier.fillMaxWidth().height(84.dp),
                                )
                            }
                        }
                    }
                }
                ThrottlePill.PRIMARY -> {
                    val original = state.inputKfvpdksd
                    val calculated = state.outputMap.takeIf { state.hasResult }
                    val rows = maxOf(original?.zAxis?.size ?: 0, calculated?.zAxis?.size ?: 0, 6)
                    val tableHeight = mapPanelTableHeight(rows)
                    Plate(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
                        state.cwldrplsNote?.let {
                            Text(
                                text = it,
                                style = TqTheme.typography.bodySmall,
                                color = tq.warn,
                                modifier = Modifier.padding(bottom = MxtDimens.space2).testTag("kfvpdksd-cwldrpls"),
                            )
                        }
                        OriginalAndCalculated(
                            name = primaryTitle,
                            original = original,
                            calculated = calculated,
                            onEdited = vm::editCalculatedMap,
                            onReset = if (state.isOutputEdited) vm::resetCalculatedEdits else null,
                            onMapPasted = vm::pasteCalculatedMap,
                            tag = "kfvpdksd",
                            modifier = Modifier.fillMaxWidth().height(tableHeight),
                            ringed = { r, c -> cellDiffers(original, calculated, r, c) },
                        )
                    }
                }
                ThrottlePill.SIBLING -> {
                    val sibling = state.siblingPair
                    if (sibling != null) {
                        val original = sibling.second
                        val calculated = state.steadyMap.takeIf { state.hasResult }
                        val rows = maxOf(original.zAxis.size, calculated?.zAxis?.size ?: 0, 6)
                        Plate(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
                            OriginalAndCalculated(
                                name = "${sibling.first.tableName} · steady",
                                original = original,
                                calculated = calculated,
                                onEdited = vm::editSteadyMap,
                                onReset = if (state.isSteadyEdited) vm::resetSteadyEdits else null,
                                onMapPasted = vm::pasteSteadyMap,
                                tag = "kfvpdkse",
                                modifier = Modifier.fillMaxWidth().height(mapPanelTableHeight(rows)),
                                ringed = { r, c -> cellDiffers(original, calculated, r, c) },
                            )
                        }
                    }
                }
            }
        }
    }
}
