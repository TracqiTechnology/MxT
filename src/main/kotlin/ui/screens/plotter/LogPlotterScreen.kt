package ui.screens.plotter

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import data.project.Car
import ui.screens.projects.definitionsFromFile
import ui.screens.projects.ImportBinDialog
import java.io.File
import di.rememberAppProjectRepository
import di.rememberLogPlotterViewModel
import domain.model.logplotter.*
import domain.model.optimizer.PullSegmenter.PullQuality
import ui.components.InteractiveMultiPaneChart
import ui.components.KnockRailSample
import ui.components.LocalFileChooser
import ui.components.PaneKeySpec
import ui.components.PlotBand
import ui.components.PlotPaneSpec
import ui.components.PlotTrace
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.PlateVariant
import ui.theme.TqColors
import ui.theme.TqFonts
import ui.theme.TqTheme
import java.util.Locale
import kotlin.math.abs

/**
 * Interactive multi-log plotter, Virtual Dyno, arbitrary ET calculator, and Aggregate Cohort
 * comparison workspace following the TracQi "Plotter: data on the left, channels on the panes" design:
 * - Collapsible 300dp left data panel (`Pulls | Sets | Full log`)
 * - Single-row 44dp top command bar (underline view tabs, channel dropdown with a filter, categorized
 *   checkbox list and `Auto, by unit` pane/axis matrix, dyno readout setup pill, and `EXPORT` menu)
 * - Compact chamfered Summary Plate (6-column single-pull KPI + Times plate, multi-pull overlay
 *   table, or Aggregate Sets cohort comparison table with Welch p-values)
 * - Unified chamfered multi-pane chart plate with live-cursor channel keys directly on the panes,
 *   20dp top Knock impulse rail, anchored two-column categorized channel picker with sparklines
 *   and collapsible cylinder families, and footer X-axis selector
 * - Right-side 380dp chamfered Dyno Setup slide-over drawer
 */
@Composable
fun LogPlotterScreen(
    car: Car,
    initialLogId: String? = null,
    run: PlotterRun? = null,
) {
    val tq = TqTheme.colors
    val fileChooser = LocalFileChooser.current
    val projectRepo = rememberAppProjectRepository()
    val vm = rememberLogPlotterViewModel()
    vm.bindCar(car, initialLogId, run)
    val state by vm.uiState.collectAsState()
    var importingBin by remember(car.id) { mutableStateOf<File?>(null) }
    var importError by remember(car.id) { mutableStateOf<String?>(null) }

    // The same import dialog as Revisions: name, date, whether it is on the car, and its definition.
    importingBin?.let { file ->
        val library = remember(car) { car.effectiveLibrary() }
        ImportBinDialog(
            file = file,
            library = library,
            initialDefinitionId = library.firstOrNull {
                it.definitions.normalized() == car.definitions.normalized()
            }?.id,
            onAddDefinition = {
                fileChooser.open("Add definition file", { name ->
                    name.endsWith(".xdf", true) || name.endsWith(".kp", true) || name.endsWith(".a2l", true)
                })?.let { picked ->
                    runCatching { projectRepo.addDefinition(car.id, definitionsFromFile(picked)) }
                        .onFailure { importError = "Could not add ${picked.name}: ${it.message}" }
                        .getOrNull()
                }
            },
            onDismiss = { importingBin = null },
            onImport = { name, flashed, onTheCar, definitionId ->
                importError = runCatching {
                    projectRepo.importRevision(car.id, file, name, flashed, onTheCar, definitionId = definitionId)
                }.exceptionOrNull()?.let { "Could not import ${file.name}: ${it.message}" }
                importingBin = null
            },
        )
    }

    // Entity colors ordered for maximum contrast on dark & light backgrounds (Amber, Blue, Lime, Violet, Mint, Pink)
    val entityPalette = remember(tq) {
        listOf(tq.amber, tq.blue, tq.lime, tq.chart[5], tq.mint, tq.chart[6])
    }
    val channelPalette = remember(tq) {
        listOf(tq.amber, tq.blue, tq.mint, tq.lime, tq.chart[5], tq.chart[6], tq.chart[7], tq.chart[8])
    }

    val plotMode = state.plotMode
    val units = state.units
    val dynoProfile = state.dynoProfile
    val pullFilter = state.pullFilter
    val etRanges = state.etRanges
    val paneConfigs = state.paneConfigs
    val activePulls = state.activePulls
    val filteredPulls = state.filteredPulls
    val loadedTables = state.loadedTables
    val tablesById = state.tablesById
    val nonEmptyCohortResults = state.nonEmptyCohortResults
    val allCohortTables = state.allCohortTables
    val allCohortTablesById = state.allCohortTablesById
    val effectiveTables = state.effectiveTables
    val parameterCatalog = state.parameterCatalog
    val catalogById = state.catalogById

    // Lazy cached waveform sparkline provider for the two-column channel picker
    val sparklinePull = remember(plotMode, activePulls, filteredPulls, nonEmptyCohortResults) {
        when (plotMode) {
            PlotMode.WOT_PULLS -> activePulls.firstOrNull() ?: filteredPulls.firstOrNull()
            PlotMode.AGGREGATE_SETS -> nonEmptyCohortResults.firstOrNull()?.pulls?.firstOrNull()
            PlotMode.FULL_LOG -> null
        }
    }
    val sparklineTable = remember(plotMode, sparklinePull, tablesById, allCohortTablesById, loadedTables) {
        when (plotMode) {
            PlotMode.WOT_PULLS -> sparklinePull?.let { tablesById[it.logId] } ?: loadedTables.firstOrNull()
            PlotMode.AGGREGATE_SETS -> sparklinePull?.let { allCohortTablesById[it.logId] } ?: allCohortTables.firstOrNull()
            PlotMode.FULL_LOG -> loadedTables.firstOrNull()
        }
    }
    val sparklineCache = remember(sparklinePull?.pullId, sparklineTable?.id, units, dynoProfile.showCrankEstimate) {
        HashMap<String, FloatArray?>()
    }
    val sparklineProvider: (String) -> FloatArray? = remember(sparklineCache, sparklinePull, sparklineTable) {
        { channelId ->
            sparklineCache.getOrPut(channelId) {
                LogChannelCatalog.computeSparkline(channelId, sparklinePull, sparklineTable, sampleCount = 28)
            }
        }
    }

    // Single-pull dedicated Knock Rail impulse samples
    val knockRailSamples: List<KnockRailSample> = remember(plotMode, activePulls, tablesById, state.xAxisSelection, units) {
        if (plotMode != PlotMode.WOT_PULLS || activePulls.size != 1) return@remember emptyList()
        val pull = activePulls.first()
        val table = tablesById[pull.logId] ?: return@remember emptyList()
        val knockCh = table.channel(DerivedChannelIds.MAX_KNOCK_DEG) ?: return@remember emptyList()
        val xs = extractPullXValues(pull, table, state.xAxisSelection, units == PlotterUnits.IMPERIAL)
        val out = ArrayList<KnockRailSample>()
        for (k in pull.dyno.rowIndices.indices) {
            val v = knockCh.values.getOrNull(pull.dyno.rowIndices[k]) ?: Double.NaN
            val x = xs.getOrNull(k) ?: Double.NaN
            if (x.isFinite() && v.isFinite() && v >= 0.1) {
                out += KnockRailSample(x, v)
            }
        }
        out
    }

    // Build synchronized PlotPaneSpecs for the active mode
    val panes = remember(
        paneConfigs, plotMode, state.xAxisSelection, units, dynoProfile.showCrankEstimate,
        activePulls, loadedTables, tablesById,
        nonEmptyCohortResults, allCohortTablesById, state.showStdBands, state.showIndividualPullsInSets,
        catalogById, tq, entityPalette, channelPalette,
    ) {
        if (plotMode == PlotMode.AGGREGATE_SETS) {
            buildUnifiedAggregatePlotPanes(
                paneConfigs = paneConfigs,
                units = units,
                cohorts = nonEmptyCohortResults,
                tablesById = allCohortTablesById,
                catalogById = catalogById,
                showStdBands = state.showStdBands,
                showIndividualPulls = state.showIndividualPullsInSets,
                entityPalette = entityPalette,
                channelPalette = channelPalette,
                coral = tq.coral,
            )
        } else {
            buildUnifiedPlotPanes(
                paneConfigs = paneConfigs,
                plotMode = plotMode,
                xAxisSelection = state.xAxisSelection,
                units = units,
                pulls = activePulls,
                tables = loadedTables,
                tablesById = tablesById,
                catalogById = catalogById,
                entityPalette = entityPalette,
                channelPalette = channelPalette,
                coral = tq.coral,
            )
        }
    }

    val effectiveXAxisSelection = state.effectiveXAxisSelection
    val effectiveXLabel = effectiveXAxisSelection.chartAxisName
    val xUnit = when (effectiveXAxisSelection) {
        is PlotterXAxisSelection.Standard -> when (effectiveXAxisSelection.axis) {
            PlotterXAxis.RPM -> "rpm"
            PlotterXAxis.PULL_TIME, PlotterXAxis.TIME -> "s"
            PlotterXAxis.SPEED -> units.speedLabel
        }
        is PlotterXAxisSelection.Channel -> effectiveXAxisSelection.unit
    }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .background(tq.bg)
            .testTag("log-plotter-screen"),
    ) {
        // ── Left Collapsible Data Panel (`300.dp` ↔ `44.dp`) ─────────────
        PlotterDataPanel(
            expanded = state.dataPanelOpen,
            onToggleExpanded = vm::toggleDataPanel,
            plotMode = plotMode,
            onSelectMode = vm::selectPlotMode,
            logsByRevision = state.logsByRevision,
            revisionCreatedAt = state.revisionCreatedAt,
            externalLogs = state.externalLogs,
            runTables = state.runTables,
            selectedLogIds = state.selectedLogIds,
            loadedLogIds = tablesById.keys,
            isLoadingLogs = state.isLoadingLogs,
            isLoadingCohorts = state.isLoadingCohorts,
            onToggleLog = vm::toggleLog,
            onLoadRevisionLogs = vm::loadRevisionLogs,
            onSelectAllLogs = vm::selectAllLogs,
            onClearAllLogs = vm::clearAllLogs,
            onAddExternalCsv = {
                val picked = fileChooser.openMultiple("Open CSV Log Files") { name ->
                    name.endsWith(".csv", ignoreCase = true) || name.endsWith(".log", ignoreCase = true)
                }
                vm.addExternalCsvFiles(picked)
            },
            onRemoveExternal = vm::removeExternalLog,
            allDetectedPulls = state.allDetectedPulls,
            filteredPulls = filteredPulls,
            selectedPullIds = state.selectedPullIds,
            pullFilter = pullFilter,
            onPullFilterChange = vm::updatePullFilter,
            units = units,
            showCrank = dynoProfile.showCrankEstimate,
            entityPalette = entityPalette,
            onTogglePull = vm::togglePull,
            onSelectBestPerLog = vm::selectBestPullPerLog,
            onClearPulls = vm::clearSelectedPulls,
            cohorts = state.cohorts,
            cohortResults = state.cohortResults,
            availableRevisions = state.availableRevisions,
            otherCars = state.otherCars,
            showStdBands = state.showStdBands,
            onShowStdBandsChange = vm::setShowStdBands,
            showIndividualPulls = state.showIndividualPullsInSets,
            onShowIndividualPullsChange = vm::setShowIndividualPullsInSets,
            onAddCohort = vm::addCohort,
            onUpdateCohort = vm::updateCohort,
            onRemoveCohort = vm::removeCohort,
            onPickFolderForCohort = { cohortId ->
                fileChooser.openDirectory("Select Log Folder")?.let { vm.addFolderToCohort(cohortId, it) }
            },
            onPickFilesForCohort = { cohortId ->
                val picked = fileChooser.openMultiple("Select CSV Logs for Set") { name ->
                    name.endsWith(".csv", ignoreCase = true) || name.endsWith(".log", ignoreCase = true)
                }
                vm.addFilesToCohort(cohortId, picked)
            },
            onImportBin = if (car.revisions.isEmpty()) {
                { fileChooser.open("Import BIN", { it.endsWith(".bin", ignoreCase = true) })?.let { importingBin = it } }
            } else null,
            importBinError = importError,
        )

        // ── Main Workspace + Floating Dyno Setup Slide-Over ──────────────
        Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // 1. Single-Row 44dp Top Command Bar
                Row(
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // Underline View Tabs (Dyno | Boost | Fueling | Ignition)
                    Row(
                        modifier = Modifier.drawBehind {
                            drawLine(tq.line, Offset(0f, size.height - 0.5f), Offset(size.width, size.height - 0.5f), strokeWidth = 1f)
                        },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        listOf(
                            PlotterPreset.DYNO to "Dyno",
                            PlotterPreset.BOOST_SPOOL to "Boost",
                            PlotterPreset.FUELING_AFR to "Fueling",
                            PlotterPreset.IGNITION_KNOCK to "Ignition",
                        ).forEach { (p, label) ->
                            val selected = state.activeViewPreset == p
                            Row(
                                modifier = Modifier
                                    .height(44.dp)
                                    .drawBehind {
                                        if (selected) {
                                            val h = 2.dp.toPx()
                                            drawRect(tq.violet, topLeft = Offset(0f, size.height - h), size = androidx.compose.ui.geometry.Size(size.width, h))
                                        }
                                    }
                                    .clickable { vm.selectViewPreset(p) }
                                    .padding(horizontal = 12.dp)
                                    .testTag("plotter-preset-${p.name}"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Text(
                                    text = label,
                                    fontSize = 12.sp,
                                    fontFamily = TqFonts.Mono,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (selected) tq.text else tq.text2,
                                    maxLines = 1,
                                )
                                if (selected && state.userCustomizedPanes) {
                                    Text("•", fontSize = 12.sp, fontFamily = TqFonts.Mono, fontWeight = FontWeight.Bold, color = tq.amber)
                                }
                            }
                        }
                    }

                    if (state.userCustomizedPanes) {
                        AmberLink(
                            label = "Reset",
                            testTag = "plotter-reset-view",
                            tq = tq,
                            onClick = vm::resetCustomPanes,
                        )
                    }

                    // Channel dropdown: filter + categorized checkbox list + `Add to` unit matrix
                    CommandBarChannelDropdown(
                        catalog = parameterCatalog,
                        catalogById = catalogById,
                        paneConfigs = paneConfigs,
                        onToggleFromSearch = vm::handleSearchToggle,
                        onOpened = vm::dismissAxisPicker,
                        modifier = Modifier.weight(1f),
                    )

                    // Dyno Readout Pill Trigger -> opens right-side 380dp Dyno Setup Drawer
                    Row(
                        modifier = Modifier
                            .height(38.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (state.setupDrawerOpen) tq.violetFill else Color.Transparent)
                            .border(
                                width = 1.dp,
                                color = if (state.setupDrawerOpen) tq.violet else tq.outlineBorder,
                                shape = RoundedCornerShape(999.dp),
                            )
                            .clickable(onClick = vm::toggleSetupDrawer)
                            .padding(start = 14.dp, end = 10.dp)
                            .testTag("plotter-setup-toggle"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = state.readoutPillText,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = tq.text,
                            maxLines = 1,
                        )
                        Icon(Icons.Default.ArrowDropDown, contentDescription = "Dyno setup", tint = tq.text2, modifier = Modifier.size(16.dp))
                    }

                    // EXPORT Pill Button + Dropdown (Summary CSV / Chart PNG)
                    val canExportCsv = if (plotMode == PlotMode.AGGREGATE_SETS) nonEmptyCohortResults.isNotEmpty() else activePulls.isNotEmpty()
                    val canExportPng = panes.any { pane -> pane.traces.any { it.points.isNotEmpty() } }
                    Box {
                        Box(
                            modifier = Modifier
                                .height(38.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .border(1.dp, tq.outlineBorder, RoundedCornerShape(999.dp))
                                .clickable { vm.setExportMenuOpen(true) }
                                .padding(horizontal = 16.dp)
                                .testTag("plotter-export-menu"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "EXPORT",
                                fontSize = 12.sp,
                                fontFamily = TqFonts.Mono,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.3.sp,
                                color = tq.text,
                            )
                        }
                        DropdownMenu(expanded = state.exportMenuOpen, onDismissRequest = { vm.setExportMenuOpen(false) }) {
                            DropdownMenuItem(
                                text = { Text("Export summary CSV", fontSize = 12.5.sp) },
                                enabled = canExportCsv,
                                modifier = Modifier.testTag("plotter-export-csv"),
                                onClick = {
                                    vm.setExportMenuOpen(false)
                                    val defaultName = if (plotMode == PlotMode.AGGREGATE_SETS) {
                                        "${car.name.replace(Regex("[^A-Za-z0-9_-]"), "_")}_cohort_comparison.csv"
                                    } else {
                                        "${car.name.replace(Regex("[^A-Za-z0-9_-]"), "_")}_dyno_pulls.csv"
                                    }
                                    fileChooser.save("Export Summary CSV", defaultName)?.let(vm::exportSummaryCsv)
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Export chart PNG", fontSize = 12.5.sp) },
                                enabled = canExportPng,
                                modifier = Modifier.testTag("plotter-export-png"),
                                onClick = {
                                    vm.setExportMenuOpen(false)
                                    val presetSlug = state.activeViewPreset.name.lowercase(Locale.ROOT)
                                    fileChooser.save(
                                        "Export Plot PNG",
                                        "${car.name.replace(Regex("[^A-Za-z0-9_-]"), "_")}_$presetSlug.png"
                                    )?.let { dest ->
                                        vm.exportChartPng(dest, panes, effectiveXLabel, xUnit)
                                    }
                                },
                            )
                        }
                    }
                }

                // Optional status toast (e.g. export saved)
                state.statusNotice?.let { msg ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(tq.plate1)
                            .border(1.dp, tq.line, RoundedCornerShape(8.dp))
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(msg, fontSize = 11.5.sp, fontFamily = TqFonts.Mono, color = tq.text2, modifier = Modifier.weight(1f))
                        IconButton(onClick = vm::dismissStatusNotice, modifier = Modifier.size(18.dp)) {
                            Icon(Icons.Default.Close, contentDescription = "Dismiss", tint = tq.text3, modifier = Modifier.size(14.dp))
                        }
                    }
                }

                // 2. Compact Chamfered Summary Plate (Single Pull KPIs / Multi-Pull Table / Aggregate Sets Table)
                val isLoadingActiveMode = if (plotMode == PlotMode.AGGREGATE_SETS) state.isLoadingCohorts else state.isLoadingLogs
                val hasPlottedContent = panes.any { pane -> pane.traces.any { it.points.isNotEmpty() } }
                val loadingMessage = if (plotMode == PlotMode.AGGREGATE_SETS) {
                    state.cohortLoadProgress ?: "Loading set logs and aggregating WOT pulls…"
                } else {
                    "Loading logs and detecting WOT pulls…"
                }

                if (isLoadingActiveMode && hasPlottedContent) {
                    Plate(contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp), modifier = Modifier.fillMaxWidth()) {
                        PlotterLoadingRow(
                            label = loadingMessage,
                            testTag = "plotter-summary-loading",
                            tq = tq,
                        )
                    }
                } else if (plotMode == PlotMode.AGGREGATE_SETS) {
                    if (nonEmptyCohortResults.isNotEmpty()) {
                        AggregateComparisonPlate(
                            cohorts = nonEmptyCohortResults,
                            deltas = state.cohortDeltas,
                            etRanges = etRanges,
                            profile = dynoProfile,
                            units = units,
                            entityPalette = entityPalette,
                            tq = tq,
                        )
                    } else if (!isLoadingActiveMode) {
                        Plate(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp), modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = "Assign revisions, folders of CSV logs, or cars to your sets on the left to compare mean power, torque, and times.",
                                fontSize = 12.5.sp,
                                color = tq.text2,
                            )
                        }
                    }
                } else if (plotMode == PlotMode.WOT_PULLS && activePulls.size == 1) {
                    val singlePull = activePulls.first()
                    val singleTable = tablesById[singlePull.logId]
                    val knockCylCount = remember(singlePull, singleTable) {
                        countKnockingCylinders(singlePull, singleTable)
                    }
                    SinglePullSummaryPlate(
                        pull = singlePull,
                        knockCylCount = knockCylCount,
                        profile = dynoProfile,
                        etRanges = etRanges,
                        units = units,
                        channelPalette = channelPalette,
                        tq = tq,
                    )
                } else if (plotMode == PlotMode.WOT_PULLS && activePulls.size >= 2) {
                    MultiPullComparisonPlate(
                        pulls = activePulls,
                        etRanges = etRanges,
                        showCrank = dynoProfile.showCrankEstimate,
                        units = units,
                        entityPalette = entityPalette,
                        tq = tq,
                    )
                }

                // 3. Unified Chamfered Multi-Pane Chart Plate ("channels on the panes")
                val emptyText = when {
                    plotMode == PlotMode.AGGREGATE_SETS -> "No sets with pulls yet. Assign sources to a set on the left."
                    plotMode == PlotMode.FULL_LOG -> "Nothing plotted. Check a log on the left."
                    else -> "Nothing plotted. Check a pull on the left."
                }
                InteractiveMultiPaneChart(
                    panes = panes,
                    xAxisLabel = effectiveXLabel,
                    xUnit = xUnit,
                    zoomRange = state.zoomRange,
                    onZoomChange = vm::setZoomRange,
                    knockRailSamples = knockRailSamples,
                    showEmptyPanes = effectiveTables.isNotEmpty() && (plotMode != PlotMode.WOT_PULLS || activePulls.isNotEmpty()),
                    canAddPane = paneConfigs.size < 4,
                    onAddPane = vm::addPane,
                    canRemovePane = paneConfigs.size > 1,
                    onRemovePane = vm::removePane,
                    onOpenAxisPicker = vm::openOrToggleAxisPicker,
                    onRemoveAxisChannels = { paneIdx, right, ids ->
                        vm.toggleChannelsOnAxis(paneIdx, right, ids, force = false)
                    },
                    xAxisFooterControl = {
                        FooterXAxisSpinner(
                            catalog = parameterCatalog,
                            selection = effectiveXAxisSelection,
                            lockedForSets = plotMode == PlotMode.AGGREGATE_SETS,
                            allowPullTime = plotMode == PlotMode.WOT_PULLS,
                            onSelect = vm::selectXAxis,
                        )
                    },
                    isLoading = isLoadingActiveMode,
                    loadingMessage = loadingMessage,
                    emptyMessage = emptyText,
                    overlayContent = state.activePicker?.let { (pIdx, right) ->
                        {
                            PaneChannelPickerOverlay(
                                paneIndex = pIdx,
                                useRightAxis = right,
                                paneCount = paneConfigs.size,
                                paneConfigs = paneConfigs,
                                catalog = parameterCatalog,
                                sparklineProvider = sparklineProvider,
                                onToggleChannels = vm::toggleChannelsOnAxis,
                                onDismiss = vm::dismissAxisPicker,
                            )
                        }
                    },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }

            // 4. Floating Right-Side 380dp Chamfered Dyno Setup Slide-Over Drawer
            if (state.setupDrawerOpen) {
                DynoSetupDrawer(
                    profile = dynoProfile,
                    onProfileChange = vm::previewDynoProfile,
                    onProfileSettled = vm::settleDynoProfile,
                    onPresetChosen = vm::updateDynoProfile,
                    units = units,
                    onUnitsChange = vm::updateUnits,
                    etRanges = etRanges,
                    onAddEtRange = vm::addEtRange,
                    onRemoveEtRange = vm::removeEtRange,
                    pullFilter = pullFilter,
                    onPullFilterChange = vm::updatePullFilter,
                    onDismiss = vm::dismissSetupDrawer,
                )
            }
        }
    }
}

