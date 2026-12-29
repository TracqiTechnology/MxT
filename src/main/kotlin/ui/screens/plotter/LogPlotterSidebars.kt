package ui.screens.plotter

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import data.logs.RevisionLogStore
import data.logs.StoredLog
import data.project.Car
import domain.model.logplotter.*
import domain.model.optimizer.PullSegmenter.PullQuality
import ui.components.LocalLocalizedDates
import ui.components.parseDecimalOrNull
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.PlateVariant
import ui.components.tq.TqLink
import ui.theme.TqColors
import ui.theme.TqFonts
import ui.theme.TqTheme
import java.io.File
import java.text.NumberFormat
import java.util.Locale

enum class PlotMode(val label: String) {
    WOT_PULLS("Pulls"),
    AGGREGATE_SETS("Sets"),
    FULL_LOG("Full log"),
}

data class ExternalLogSource(
    val id: String,
    val file: File,
)

/**
 * Collapsible left data panel ("Plotter: data on the left, channels on the panes"):
 * - Expanded `300.dp` panel with `Pulls | Sets | Full log` pill segmented switch
 * - Collapsed `44.dp` vertical rail (`›` expand + rotated status strip)
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlotterDataPanel(
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    plotMode: PlotMode,
    onSelectMode: (PlotMode) -> Unit,
    // Pulls & Full log data
    logsByRevision: List<Pair<Int, List<StoredLog>>>,
    revisionCreatedAt: Map<Int, String>,
    externalLogs: List<ExternalLogSource>,
    runTables: List<LogTable>,
    selectedLogIds: Set<String>,
    loadedLogIds: Set<String>,
    isLoadingLogs: Boolean,
    isLoadingCohorts: Boolean,
    onToggleLog: (String) -> Unit,
    onLoadRevisionLogs: (Int) -> Unit,
    onSelectAllLogs: () -> Unit,
    onClearAllLogs: () -> Unit,
    onAddExternalCsv: () -> Unit,
    onRemoveExternal: (String) -> Unit,
    allDetectedPulls: List<PlotterWotPull>,
    filteredPulls: List<PlotterWotPull>,
    selectedPullIds: Set<String>,
    pullFilter: PullFilterConfig,
    onPullFilterChange: (PullFilterConfig) -> Unit,
    units: PlotterUnits,
    showCrank: Boolean,
    entityPalette: List<Color>,
    onTogglePull: (String) -> Unit,
    onSelectBestPerLog: () -> Unit,
    onClearPulls: () -> Unit,
    // Aggregate Sets data
    cohorts: List<LogCohortDefinition>,
    cohortResults: List<AggregatedCohortResult>,
    availableRevisions: List<Int>,
    otherCars: List<Car>,
    showStdBands: Boolean,
    onShowStdBandsChange: (Boolean) -> Unit,
    showIndividualPulls: Boolean,
    onShowIndividualPullsChange: (Boolean) -> Unit,
    onAddCohort: () -> Unit,
    onUpdateCohort: (LogCohortDefinition) -> Unit,
    onRemoveCohort: (String) -> Unit,
    onPickFolderForCohort: (String) -> Unit,
    onPickFilesForCohort: (String) -> Unit,
    onImportBin: (() -> Unit)? = null,
    importBinError: String? = null,
) {
    val tq = TqTheme.colors
    val panelBg = if (tq.isDark) tq.nav.copy(alpha = 0.55f) else tq.nav.copy(alpha = 0.94f)

    if (!expanded) {
        val stripText = when (plotMode) {
            PlotMode.WOT_PULLS -> "PULLS · ${selectedPullIds.size}"
            PlotMode.AGGREGATE_SETS -> "SETS · ${cohorts.size}"
            PlotMode.FULL_LOG -> "LOGS · ${selectedLogIds.size}"
        }
        Column(
            modifier = Modifier
                .width(44.dp)
                .fillMaxHeight()
                .background(panelBg)
                .drawBehind {
                    drawLine(tq.line, Offset(size.width - 0.5f, 0f), Offset(size.width - 0.5f, size.height), strokeWidth = 1f)
                }
                .padding(vertical = 14.dp)
                .testTag("plotter-data-panel-collapsed"),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onToggleExpanded)
                    .testTag("plotter-panel-toggle"),
                contentAlignment = Alignment.Center,
            ) {
                Text("›", fontSize = 16.sp, fontFamily = TqFonts.Mono, fontWeight = FontWeight.Bold, color = tq.text2)
            }
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.TopCenter,
            ) {
                Text(
                    text = stripText,
                    fontSize = 10.sp,
                    fontFamily = TqFonts.Mono,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.8.sp,
                    color = tq.text3,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(top = 32.dp).rotate(90f),
                )
            }
        }
        return
    }

    Column(
        modifier = Modifier
            .width(300.dp)
            .fillMaxHeight()
            .background(panelBg)
            .drawBehind {
                drawLine(tq.line, Offset(size.width - 0.5f, 0f), Offset(size.width - 0.5f, size.height), strokeWidth = 1f)
            }
            .padding(start = 12.dp, end = 12.dp, top = 14.dp, bottom = 12.dp)
            .testTag("plotter-data-panel"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. Pill segmented Plot Mode switcher: Pulls | Sets | Full log
        PlotterSegmentedPill(
            options = PlotMode.entries,
            selected = plotMode,
            label = { it.label },
            testTagFor = { "plotter-mode-${it.name}" },
            onSelect = onSelectMode,
            tq = tq,
        )

        // 2. Mode body
        when (plotMode) {
            PlotMode.WOT_PULLS -> PullsPanelBody(
                logsByRevision = logsByRevision,
                revisionCreatedAt = revisionCreatedAt,
                externalLogs = externalLogs,
                runTables = runTables,
                selectedLogIds = selectedLogIds,
                loadedLogIds = loadedLogIds,
                isLoadingLogs = isLoadingLogs,
                onLoadRevisionLogs = onLoadRevisionLogs,
                onToggleLog = onToggleLog,
                allDetectedPulls = allDetectedPulls,
                filteredPulls = filteredPulls,
                selectedPullIds = selectedPullIds,
                pullFilter = pullFilter,
                onPullFilterChange = onPullFilterChange,
                units = units,
                showCrank = showCrank,
                entityPalette = entityPalette,
                onTogglePull = onTogglePull,
                onSelectBestPerLog = onSelectBestPerLog,
                onClearPulls = onClearPulls,
                onAddExternalCsv = onAddExternalCsv,
                onImportBin = onImportBin,
                importBinError = importBinError,
                onToggleExpanded = onToggleExpanded,
                tq = tq,
                modifier = Modifier.weight(1f),
            )

            PlotMode.AGGREGATE_SETS -> AggregateSetsPanelBody(
                cohorts = cohorts,
                cohortResults = cohortResults,
                isLoadingCohorts = isLoadingCohorts,
                availableRevisions = availableRevisions,
                otherCars = otherCars,
                pullFilter = pullFilter,
                onPullFilterChange = onPullFilterChange,
                showStdBands = showStdBands,
                onShowStdBandsChange = onShowStdBandsChange,
                showIndividualPulls = showIndividualPulls,
                onShowIndividualPullsChange = onShowIndividualPullsChange,
                entityPalette = entityPalette,
                onAddCohort = onAddCohort,
                onUpdateCohort = onUpdateCohort,
                onRemoveCohort = onRemoveCohort,
                onPickFolderForCohort = onPickFolderForCohort,
                onPickFilesForCohort = onPickFilesForCohort,
                onToggleExpanded = onToggleExpanded,
                tq = tq,
                modifier = Modifier.weight(1f),
            )

            PlotMode.FULL_LOG -> FullLogPanelBody(
                logsByRevision = logsByRevision,
                revisionCreatedAt = revisionCreatedAt,
                externalLogs = externalLogs,
                runTables = runTables,
                selectedLogIds = selectedLogIds,
                onToggleLog = onToggleLog,
                onSelectAllLogs = onSelectAllLogs,
                onClearAllLogs = onClearAllLogs,
                onAddExternalCsv = onAddExternalCsv,
                onRemoveExternal = onRemoveExternal,
                onImportBin = onImportBin,
                importBinError = importBinError,
                onToggleExpanded = onToggleExpanded,
                tq = tq,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Pulls Mode Body (Claude Design PlotterPulls.dc.html)
// ─────────────────────────────────────────────────────────────────────────────

@Composable
private fun PullsPanelBody(
    logsByRevision: List<Pair<Int, List<StoredLog>>>,
    revisionCreatedAt: Map<Int, String>,
    externalLogs: List<ExternalLogSource>,
    runTables: List<LogTable>,
    selectedLogIds: Set<String>,
    loadedLogIds: Set<String>,
    isLoadingLogs: Boolean,
    onLoadRevisionLogs: (Int) -> Unit,
    onToggleLog: (String) -> Unit,
    allDetectedPulls: List<PlotterWotPull>,
    filteredPulls: List<PlotterWotPull>,
    selectedPullIds: Set<String>,
    pullFilter: PullFilterConfig,
    onPullFilterChange: (PullFilterConfig) -> Unit,
    units: PlotterUnits,
    showCrank: Boolean,
    entityPalette: List<Color>,
    onTogglePull: (String) -> Unit,
    onSelectBestPerLog: () -> Unit,
    onClearPulls: () -> Unit,
    onAddExternalCsv: () -> Unit,
    onImportBin: (() -> Unit)?,
    importBinError: String?,
    onToggleExpanded: () -> Unit,
    tq: TqColors,
    modifier: Modifier = Modifier,
) {
    // Gear filter pills: GEAR  All  2nd  3rd  4th  5th
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Kicker("Gear", modifier = Modifier.padding(end = 6.dp))
        GearFilterPill("All", pullFilter.gearFilter == null, "plotter-gear-filter-all", tq) {
            onPullFilterChange(pullFilter.copy(gearFilter = null))
        }
        listOf(2 to "2nd", 3 to "3rd", 4 to "4th", 5 to "5th").forEach { (g, lbl) ->
            GearFilterPill(lbl, pullFilter.gearFilter == g, "plotter-gear-filter-$g", tq) {
                onPullFilterChange(pullFilter.copy(gearFilter = if (pullFilter.gearFilter == g) null else g))
            }
        }
    }

    // Good pulls only + Best + Clear
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier
                .clickable { onPullFilterChange(pullFilter.copy(goodPullsOnly = !pullFilter.goodPullsOnly)) }
                .testTag("plotter-good-only"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Checkbox(
                checked = pullFilter.goodPullsOnly,
                onCheckedChange = { onPullFilterChange(pullFilter.copy(goodPullsOnly = it)) },
                colors = CheckboxDefaults.colors(checkedColor = tq.violet, checkmarkColor = tq.onAccent),
                modifier = Modifier.size(16.dp),
            )
            Text("Good pulls only", fontSize = 12.5.sp, color = tq.text2)
        }
        Spacer(Modifier.weight(1f))
        AmberLink("Best", "plotter-pulls-best", onClick = onSelectBestPerLog, tq = tq)
        AmberLink("Clear", "plotter-pulls-clear", onClick = onClearPulls, tq = tq)
    }

    // Collapsible revision groups
    val defaultOpenRevs = remember(logsByRevision) {
        logsByRevision.take(2).map { it.first }.toSet()
    }
    var openRevisions by remember(logsByRevision) { mutableStateOf(defaultOpenRevs) }
    var externalGroupOpen by remember { mutableStateOf(true) }

    val dates = LocalLocalizedDates.current
    val recordedAtByLogId = remember(logsByRevision, dates) { recordedAtByLogId(logsByRevision, dates) }

    val filteredByRev = remember(filteredPulls) { filteredPulls.filterNot { it.isSimulated }.groupBy { it.revision } }
    val allByRev = remember(allDetectedPulls) { allDetectedPulls.filterNot { it.isSimulated }.groupBy { it.revision } }
    val activeOrdered = remember(filteredPulls, selectedPullIds) {
        filteredPulls.filter { it.pullId in selectedPullIds }
    }
    val isImp = units == PlotterUnits.IMPERIAL
    val pwrUnit = if (showCrank) units.crankPowerLabel.lowercase(Locale.ROOT) else units.wheelPowerLabel.lowercase(Locale.ROOT)

    Column(
        modifier = modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (runTables.isNotEmpty()) {
            RunRows(runTables, selectedLogIds, onToggleLog, tq)
            filteredPulls.filter { it.isSimulated }.forEach { pull ->
                val checked = pull.pullId in selectedPullIds
                val activeIdx = activeOrdered.indexOfFirst { it.pullId == pull.pullId }
                PullRowItem(
                    pull = pull,
                    checked = checked,
                    checkboxAccent = if (checked && activeOrdered.size > 1 && activeIdx >= 0) entityPalette[activeIdx % entityPalette.size] else tq.violet,
                    isImp = isImp,
                    showCrank = showCrank,
                    pwrUnit = pwrUnit,
                    onToggle = { onTogglePull(pull.pullId) },
                    tq = tq,
                )
            }
        }
        if (logsByRevision.isEmpty() && externalLogs.isEmpty()) {
            Text(
                text = noLogsText(hasRevisions = revisionCreatedAt.isNotEmpty()),
                fontSize = 12.sp,
                color = tq.text3,
                modifier = Modifier.padding(vertical = 12.dp),
            )
        } else {
            logsByRevision.forEach { (rev, revLogs) ->
                val isOpen = rev in openRevisions
                val anySelected = revLogs.any { it.id in selectedLogIds }
                val isRevLoading = isLoadingLogs && revLogs.any { it.id in selectedLogIds && it.id !in loadedLogIds }
                val visPulls = filteredByRev[rev].orEmpty()
                val totalPulls = allByRev[rev].orEmpty()
                val hiddenCount = (totalPulls.size - visPulls.size).coerceAtLeast(0)
                val logWord = if (revLogs.size == 1) "log" else "logs"
                val pullWord = if (visPulls.size == 1) "pull" else "pulls"
                val meta = when {
                    isRevLoading -> "${revLogs.size} $logWord · loading…"
                    anySelected -> "${revLogs.size} $logWord · ${visPulls.size} $pullWord"
                    else -> "${revLogs.size} $logWord"
                }

                RevisionGroupHeader(
                    title = RevisionLogStore.revisionLabel(rev),
                    date = revisionHeaderDate(rev, revisionCreatedAt[rev], dates),
                    meta = meta,
                    expanded = isOpen,
                    testTag = "plotter-rev-group-$rev",
                    onClick = {
                        if (!anySelected) {
                            onLoadRevisionLogs(rev)
                            openRevisions = openRevisions + rev
                        } else {
                            openRevisions = if (isOpen) openRevisions - rev else openRevisions + rev
                        }
                    },
                    tq = tq,
                )

                if (isOpen) {
                    if (!anySelected) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(start = 24.dp, top = 2.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AmberLink("Load ${revLogs.size} $logWord", "plotter-load-rev-$rev", onClick = { onLoadRevisionLogs(rev) }, tq = tq)
                        }
                    } else if (isRevLoading && visPulls.isEmpty()) {
                        PlotterLoadingRow(
                            label = "Loading ${revLogs.size} $logWord…",
                            testTag = "plotter-rev-loading-$rev",
                            tq = tq,
                            modifier = Modifier.padding(start = 24.dp, top = 4.dp, bottom = 10.dp),
                        )
                    } else if (visPulls.isEmpty()) {
                        Text(
                            text = if (hiddenCount > 0) {
                                "$hiddenCount other ${if (hiddenCount == 1) "pull" else "pulls"} hidden by the filters"
                            } else {
                                "No WOT pulls detected in ${RevisionLogStore.revisionLabel(rev)}."
                            },
                            fontSize = 11.5.sp,
                            color = tq.text3,
                            modifier = Modifier.padding(start = 24.dp, top = 2.dp, bottom = 10.dp),
                        )
                    } else {
                        visPulls.forEach { pull ->
                            val checked = pull.pullId in selectedPullIds
                            val activeIdx = activeOrdered.indexOfFirst { it.pullId == pull.pullId }
                            val cbAccent = when {
                                !checked -> tq.violet
                                activeOrdered.size > 1 && activeIdx >= 0 -> entityPalette[activeIdx % entityPalette.size]
                                else -> tq.violet
                            }
                            PullRowItem(
                                pull = pull,
                                checked = checked,
                                checkboxAccent = cbAccent,
                                isImp = isImp,
                                showCrank = showCrank,
                                pwrUnit = pwrUnit,
                                recordedAt = recordedAtByLogId[pull.logId],
                                onToggle = { onTogglePull(pull.pullId) },
                                tq = tq,
                            )
                        }
                        if (isRevLoading) {
                            PlotterLoadingRow(
                                label = "Loading logs…",
                                testTag = "plotter-rev-loading-$rev",
                                tq = tq,
                                modifier = Modifier.padding(start = 24.dp, top = 4.dp, bottom = 10.dp),
                            )
                        }
                        if (hiddenCount > 0) {
                            Text(
                                text = "$hiddenCount other ${if (hiddenCount == 1) "pull" else "pulls"} hidden by the filters",
                                style = TqTheme.typography.bodySmall,
                                color = tq.text3,
                                modifier = Modifier.padding(start = 24.dp, top = 2.dp, bottom = 10.dp),
                            )
                        }
                    }
                }
            }

            if (externalLogs.isNotEmpty()) {
                val extPulls = filteredByRev[null].orEmpty()
                val extAll = allByRev[null].orEmpty()
                val hiddenCount = (extAll.size - extPulls.size).coerceAtLeast(0)
                val anyExtSelected = externalLogs.any { it.id in selectedLogIds }
                val isExtLoading = isLoadingLogs && externalLogs.any { it.id in selectedLogIds && it.id !in loadedLogIds }
                val logWord = if (externalLogs.size == 1) "log" else "logs"
                val pullWord = if (extPulls.size == 1) "pull" else "pulls"
                val extMeta = when {
                    isExtLoading -> "${externalLogs.size} $logWord · loading…"
                    anyExtSelected -> "${externalLogs.size} $logWord · ${extPulls.size} $pullWord"
                    else -> "${externalLogs.size} $logWord"
                }

                RevisionGroupHeader(
                    title = "External",
                    meta = extMeta,
                    expanded = externalGroupOpen,
                    testTag = "plotter-rev-group-external",
                    onClick = { externalGroupOpen = !externalGroupOpen },
                    tq = tq,
                )
                if (externalGroupOpen) {
                    if (!anyExtSelected) {
                        Text(
                            text = "No external logs selected.",
                            style = TqTheme.typography.bodySmall,
                            color = tq.text3,
                            modifier = Modifier.padding(start = 24.dp, top = 2.dp, bottom = 10.dp),
                        )
                    } else if (isExtLoading && extPulls.isEmpty()) {
                        PlotterLoadingRow(
                            label = "Loading ${externalLogs.size} $logWord…",
                            testTag = "plotter-rev-loading-external",
                            tq = tq,
                            modifier = Modifier.padding(start = 24.dp, top = 4.dp, bottom = 10.dp),
                        )
                    } else if (extPulls.isEmpty()) {
                        Text(
                            text = if (hiddenCount > 0) {
                                "$hiddenCount other ${if (hiddenCount == 1) "pull" else "pulls"} hidden by the filters"
                            } else {
                                "No WOT pulls detected in External."
                            },
                            style = TqTheme.typography.bodySmall,
                            color = tq.text3,
                            modifier = Modifier.padding(start = 24.dp, top = 2.dp, bottom = 10.dp),
                        )
                    } else {
                        extPulls.forEach { pull ->
                            val checked = pull.pullId in selectedPullIds
                            val activeIdx = activeOrdered.indexOfFirst { it.pullId == pull.pullId }
                            val cbAccent = when {
                                !checked -> tq.violet
                                activeOrdered.size > 1 && activeIdx >= 0 -> entityPalette[activeIdx % entityPalette.size]
                                else -> tq.violet
                            }
                            PullRowItem(
                                pull = pull,
                                checked = checked,
                                checkboxAccent = cbAccent,
                                isImp = isImp,
                                showCrank = showCrank,
                                pwrUnit = pwrUnit,
                                onToggle = { onTogglePull(pull.pullId) },
                                tq = tq,
                            )
                        }
                        if (isExtLoading) {
                            PlotterLoadingRow(
                                label = "Loading logs…",
                                testTag = "plotter-rev-loading-external",
                                tq = tq,
                                modifier = Modifier.padding(start = 24.dp, top = 4.dp, bottom = 10.dp),
                            )
                        }
                        if (hiddenCount > 0) {
                            Text(
                                text = "$hiddenCount other ${if (hiddenCount == 1) "pull" else "pulls"} hidden by the filters",
                                style = TqTheme.typography.bodySmall,
                                color = tq.text3,
                                modifier = Modifier.padding(start = 24.dp, top = 2.dp, bottom = 10.dp),
                            )
                        }
                    }
                }
            }
        }
    }

    // Optional no-BIN notice above footer (`QuickPlotter`)
    if (onImportBin != null) {
        PlotterNoBinFooter(onImportBin = onImportBin, tq = tq)
    }
    if (importBinError != null) {
        Text(
            text = importBinError,
            style = TqTheme.typography.bodySmall,
            color = tq.bad,
            modifier = Modifier.testTag("plotter-import-error"),
        )
    }

    // Bottom footer: + Add CSV…   ‹ Hide
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AmberLink("+ Add CSV…", "plotter-add-csv", onClick = onAddExternalCsv, tq = tq)
        Spacer(Modifier.weight(1f))
        MutedLink("‹ Hide", "plotter-panel-toggle", onClick = onToggleExpanded, tq = tq)
    }
}

@Composable
private fun RevisionGroupHeader(
    title: String,
    meta: String,
    expanded: Boolean,
    testTag: String,
    onClick: () -> Unit,
    tq: TqColors,
    /** Shown after [title] as `Rev. 238 · 10/14/2025`, in the quieter style of the meta line. */
    date: String? = null,
) {
    val heading = remember(title, date, tq) {
        val text = groupTitleText(title, date)
        buildAnnotatedString {
            append(text)
            addStyle(
                SpanStyle(fontFamily = TqFonts.Body, fontWeight = FontWeight.Normal, fontSize = 12.sp, color = tq.text3),
                start = title.length,
                end = text.length,
            )
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(38.dp)
            .drawBehind {
                drawLine(tq.line, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = 1f)
            }
            .clickable(onClick = onClick)
            .padding(top = 8.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = heading,
            fontFamily = TqFonts.Display,
            fontWeight = FontWeight.Bold,
            fontSize = 15.sp,
            color = tq.text,
            maxLines = 1,
        )
        Text(
            text = meta,
            fontSize = 12.sp,
            color = tq.text3,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = if (expanded) "▾" else "▸",
            fontSize = 11.sp,
            fontFamily = TqFonts.Mono,
            color = tq.text3,
        )
    }
}

@Composable
private fun PullRowItem(
    pull: PlotterWotPull,
    checked: Boolean,
    checkboxAccent: Color,
    isImp: Boolean,
    showCrank: Boolean,
    pwrUnit: String,
    onToggle: () -> Unit,
    tq: TqColors,
    /** When the pull's log was recorded, already formatted; `null` shows no line. */
    recordedAt: String? = null,
) {
    val rawPwr = if (showCrank) pull.dyno.peakCrankHp else pull.dyno.peakWhp
    val pwrVal = if (isImp) rawPwr else rawPwr * VehicleDynoProfile.HP_TO_KW
    val qualityDot = when (pull.quality) {
        PullQuality.GOOD -> tq.lime
        PullQuality.INCOMPLETE -> tq.amber
        PullQuality.SHORT -> tq.text3
        PullQuality.NOISY -> tq.coral
    }
    val qualityLabel = when (pull.quality) {
        PullQuality.GOOD -> "Good"
        PullQuality.INCOMPLETE -> "Incomplete"
        PullQuality.SHORT -> "Short"
        PullQuality.NOISY -> "Noisy"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .clickable(onClick = onToggle)
            .padding(vertical = 7.dp, horizontal = 2.dp)
            .testTag("plotter-pull-${pull.pullId}"),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = { onToggle() },
            colors = CheckboxDefaults.colors(checkedColor = checkboxAccent, checkmarkColor = tq.onAccent),
            modifier = Modifier.padding(top = 1.dp).size(16.dp),
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = "${pull.runSide ?: "Pull ${pull.pullNumber}"} · ${ordinalGear(pull.gear)}",
                fontSize = 12.5.sp,
                fontFamily = TqFonts.Mono,
                fontWeight = FontWeight.SemiBold,
                color = tq.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${fmtComma(pull.rpmStart)}–${fmtComma(pull.rpmEnd)} rpm · ${fmt1(pull.durationSec)}s",
                fontSize = 11.5.sp,
                color = tq.text3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (recordedAt != null) {
                Text(
                    text = recordedAt,
                    fontSize = 11.5.sp,
                    color = tq.text3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("plotter-pull-recorded-${pull.pullId}"),
                )
            }
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = if (pwrVal.isFinite() && pwrVal > 0.5) "${fmt0(pwrVal)} $pwrUnit" else "—",
                fontSize = 12.sp,
                fontFamily = TqFonts.Mono,
                fontWeight = FontWeight.Medium,
                color = tq.text,
                maxLines = 1,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(qualityDot))
                Text(qualityLabel, fontSize = 11.5.sp, color = tq.text3, maxLines = 1)
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Full Log Mode Body
// ─────────────────────────────────────────────────────────────────────────────

@Composable
private fun FullLogPanelBody(
    logsByRevision: List<Pair<Int, List<StoredLog>>>,
    revisionCreatedAt: Map<Int, String>,
    externalLogs: List<ExternalLogSource>,
    runTables: List<LogTable>,
    selectedLogIds: Set<String>,
    onToggleLog: (String) -> Unit,
    onSelectAllLogs: () -> Unit,
    onClearAllLogs: () -> Unit,
    onAddExternalCsv: () -> Unit,
    onRemoveExternal: (String) -> Unit,
    onImportBin: (() -> Unit)?,
    importBinError: String?,
    onToggleExpanded: () -> Unit,
    tq: TqColors,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Kicker("Car logs (${selectedLogIds.size})")
        Spacer(Modifier.weight(1f))
        AmberLink("All", "plotter-logs-all", onClick = onSelectAllLogs, tq = tq)
        AmberLink("Clear", "plotter-logs-clear", onClick = onClearAllLogs, tq = tq)
    }

    val dates = LocalLocalizedDates.current
    val recordedAtByLogId = remember(logsByRevision, dates) { recordedAtByLogId(logsByRevision, dates) }

    Column(
        modifier = modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (runTables.isNotEmpty()) RunRows(runTables, selectedLogIds, onToggleLog, tq)
        if (logsByRevision.isEmpty() && externalLogs.isEmpty()) {
            Text(
                text = noLogsText(hasRevisions = revisionCreatedAt.isNotEmpty()),
                fontSize = 12.sp,
                color = tq.text3,
                modifier = Modifier.padding(vertical = 10.dp),
            )
        } else {
            logsByRevision.forEach { (rev, revLogs) ->
                val loadedInRev = revLogs.count { it.id in selectedLogIds }
                RevisionGroupHeader(
                    title = RevisionLogStore.revisionLabel(rev),
                    date = revisionHeaderDate(rev, revisionCreatedAt[rev], dates),
                    meta = "$loadedInRev of ${revLogs.size} selected",
                    expanded = true,
                    testTag = "plotter-fulllog-rev-$rev",
                    onClick = {},
                    tq = tq,
                )
                revLogs.forEach { log ->
                    val checked = log.id in selectedLogIds
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { onToggleLog(log.id) }
                            .padding(horizontal = 4.dp, vertical = 6.dp)
                            .testTag("plotter-log-row-${log.id}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { onToggleLog(log.id) },
                            colors = CheckboxDefaults.colors(checkedColor = tq.violet, checkmarkColor = tq.onAccent),
                            modifier = Modifier.size(16.dp),
                        )
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = log.name,
                                fontSize = 12.sp,
                                fontFamily = TqFonts.Mono,
                                color = if (checked) tq.text else tq.text2,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            recordedAtByLogId[log.id]?.let { recordedAt ->
                                Text(
                                    text = recordedAt,
                                    fontSize = 11.5.sp,
                                    color = tq.text3,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.testTag("plotter-log-recorded-${log.id}"),
                                )
                            }
                        }
                    }
                }
            }

            if (externalLogs.isNotEmpty()) {
                RevisionGroupHeader(
                    title = "External",
                    meta = "${externalLogs.size} CSV",
                    expanded = true,
                    testTag = "plotter-fulllog-external",
                    onClick = {},
                    tq = tq,
                )
                externalLogs.forEach { ext ->
                    val checked = ext.id in selectedLogIds
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { onToggleLog(ext.id) }
                            .padding(horizontal = 4.dp, vertical = 6.dp)
                            .testTag("plotter-log-row-${ext.id}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { onToggleLog(ext.id) },
                            colors = CheckboxDefaults.colors(checkedColor = tq.violet, checkmarkColor = tq.onAccent),
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = ext.file.name,
                            fontSize = 12.sp,
                            fontFamily = TqFonts.Mono,
                            color = if (checked) tq.text else tq.text2,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "×",
                            fontSize = 13.sp,
                            fontFamily = TqFonts.Mono,
                            color = tq.text3,
                            modifier = Modifier.clickable { onRemoveExternal(ext.id) },
                        )
                    }
                }
            }
        }
    }

    if (onImportBin != null) {
        PlotterNoBinFooter(onImportBin = onImportBin, tq = tq)
    }
    if (importBinError != null) {
        Text(
            text = importBinError,
            style = TqTheme.typography.bodySmall,
            color = tq.bad,
            modifier = Modifier.testTag("plotter-import-error"),
        )
    }

    Row(modifier = Modifier.fillMaxWidth().padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        AmberLink("+ Add CSV…", "plotter-add-csv", onClick = onAddExternalCsv, tq = tq)
        Spacer(Modifier.weight(1f))
        MutedLink("‹ Hide", "plotter-panel-toggle", onClick = onToggleExpanded, tq = tq)
    }
}

private val PlotterWotPull.isSimulated: Boolean get() = logId.startsWith(PlotterRun.SIDE_PREFIX)

/** The simulated base and candidate of the run opened from Simulate, each ticked on its own. */
@Composable
private fun RunRows(runTables: List<LogTable>, selectedLogIds: Set<String>, onToggleLog: (String) -> Unit, tq: TqColors) {
    Kicker("Simulated run", modifier = Modifier.padding(top = 6.dp, bottom = 2.dp))
    runTables.forEach { table ->
        val checked = table.id in selectedLogIds
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(6.dp))
                .clickable { onToggleLog(table.id) }
                .padding(horizontal = 4.dp, vertical = 6.dp)
                .testTag("plotter-log-row-${table.id}"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Checkbox(
                checked = checked,
                onCheckedChange = { onToggleLog(table.id) },
                colors = CheckboxDefaults.colors(checkedColor = tq.violet, checkmarkColor = tq.onAccent),
                modifier = Modifier.size(16.dp),
            )
            Text(table.label, style = TqTheme.typography.bodySmall, color = if (checked) tq.text else tq.text2)
        }
    }
}

/** A car started from a log has no revision to import into, so its empty state points at the CSV button only. */
internal fun noLogsText(hasRevisions: Boolean): String =
    if (hasRevisions) "No logs stored on this car yet. Import logs into a revision or click + Add CSV… below."
    else "No logs stored on this car yet. Click + Add CSV… below."

/** Sidebar footer shown above `+ Add CSV…` only when the car has no BIN yet (`QuickPlotter`). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlotterNoBinFooter(onImportBin: () -> Unit, tq: TqColors) {
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                drawLine(tq.line, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = 1.dp.toPx())
            }
            .padding(top = 10.dp, bottom = 2.dp)
            .testTag("plotter-no-bin-notice"),
        verticalArrangement = Arrangement.spacedBy(2.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = "This car has no BIN yet.",
            style = TqTheme.typography.bodySmall,
            color = tq.text3,
            modifier = Modifier.align(Alignment.CenterVertically),
        )
        TqLink(
            text = "Import a BIN",
            onClick = onImportBin,
            modifier = Modifier.testTag("plotter-import-bin"),
        )
        Text(
            text = "to calibrate.",
            style = TqTheme.typography.bodySmall,
            color = tq.text3,
            modifier = Modifier.align(Alignment.CenterVertically),
        )
    }
}
