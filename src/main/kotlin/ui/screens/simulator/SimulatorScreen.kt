package ui.screens.simulator

import domain.model.logplotter.PlotterRun
import ui.components.tq.TqOutlineButton
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import data.model.EcuPlatform
import data.project.revLabel
import di.rememberSimulatorViewModel
import domain.model.simulator.coverage.SimulatedFigure
import domain.model.simulator.Me7Simulator
import domain.model.simulator.plant.BinComparisonResult
import domain.model.simulator.plant.HeldOutAccuracy
import domain.model.simulator.plant.KnockRiskLevel
import domain.model.simulator.plant.PlantCalibrationSummary
import domain.port.SimulationBinChoice
import domain.port.SimulationLogRef
import ecu.registry.EcuModules
import ui.components.ChartSeries
import ui.components.InfoTooltip
import ui.components.tq.ChipKind
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.PlateVariant
import ui.components.tq.TqChip
import ui.components.tq.TqSegmented
import ui.screens.ldrpid.BoostDisplay
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.screens.projects.ProjectType
import ui.screens.projects.projectColors
import ui.theme.ChartBlue
import ui.theme.ChartGreen
import ui.theme.TqTheme
import java.util.Locale
import kotlin.math.abs

/**
 * Interactive closed-loop engine & ECU digital twin screen.
 *
 * Calibrates the car's physical turbo, VE/airflow, fueling, virtual dyno, and knock-retard
 * plant from the car's real logs, then simulates **Base vs Candidate/Draft BIN** at 50 Hz
 * before flashing.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SimulatorScreen(onOpenPlotter: (PlotterRun) -> Unit = {}) {
    val c = projectColors()
    val tq = TqTheme.colors

    val vm = rememberSimulatorViewModel()
    val state by vm.uiState.collectAsState()
    val toolLogs = rememberToolLogs(LogTool.SIMULATOR)

    val toolLogsInput = remember(toolLogs?.reloads, toolLogs?.customised, toolLogs?.logs, toolLogs?.available) {
        toolLogs?.let { tl ->
            SimulatorToolLogsInput(
                reloads = tl.reloads,
                customised = tl.customised,
                selectedLogs = tl.logs.map { SimulationLogRef(it.id, it.sha256, it.revision, it.file, kind = it.facts.kind) },
                sameEcuLogsByRevision = tl.sameEcuAvailable.mapValues { (_, list) ->
                    list.map { SimulationLogRef(it.id, it.sha256, it.revision, it.file, kind = it.facts.kind) }
                }
            )
        }
    }
    LaunchedEffect(toolLogsInput) {
        vm.onToolLogsChanged(toolLogsInput)
    }

    val baseChoice = state.baseChoice
    val candChoice = state.candidateChoice
    val comparison = state.comparison

    val scrollState = rememberScrollState()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // ── Header + how far off the simulator was ───────────────────────
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "Engine & ECU Simulator",
                style = ProjectType.h1(),
                color = c.text,
                modifier = Modifier.weight(1f).testTag("sim-title")
            )

            comparison?.plant?.summary?.let { sum ->
                AccuracyBadge(sum, state.accuracy, tq)
            }
        }
        if (comparison != null) {
            ReplayErrorBadges(state.replay)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TqOutlineButton(
                    "Open this run in the Plotter",
                    onClick = { vm.plotterRun()?.let(onOpenPlotter) },
                    modifier = Modifier.testTag("sim-open-plotter"),
                    enabled = !state.isRunning,
                    small = true
                )
            }
        }

        // ── Calibration Logs Bar ─────────────────────────────────────────
        if (toolLogs != null) {
            val logFacts = comparison?.plant?.summary?.let { s ->
                if (s.totalSamples > 0) {
                    val srcPrefix = if (state.fallbackLogRevisions.isNotEmpty()) {
                        "Calibrated from ${state.fallbackLogRevisions.joinToString(", ") { revLabel(it) }} · "
                    } else ""
                    "$srcPrefix${s.wotPullCount} WOT pulls · ${s.wotSamples} WOT pts · ${s.fuelSamples} fuel pts" +
                        if (s.measuredLambdaSamples > 0) " · λ measured on ${s.measuredLambdaSamples} WOT pts" else ""
                } else null
            }
            Surface(
                color = c.plate,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth().border(1.dp, c.border, RoundedCornerShape(10.dp))
            ) {
                Box(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    ToolLogsBar(logs = toolLogs, facts = logFacts)
                }
            }
        }

        // ── Revision Comparison & What-If Strip ──────────────────────────
        Surface(
            color = c.plate,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth().border(1.dp, c.border, RoundedCornerShape(10.dp))
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RevisionDropdown(
                        label = "BASE BIN (PLANT REFERENCE)",
                        choices = state.binChoices,
                        selected = baseChoice,
                        onSelect = { vm.selectBaseBin(it.id) },
                        tag = "sim-base-picker",
                        modifier = Modifier.weight(1f)
                    )
                    Text("→", style = ProjectType.title(), color = c.text2)
                    RevisionDropdown(
                        label = "CANDIDATE / DRAFT BIN",
                        choices = state.binChoices,
                        selected = candChoice,
                        onSelect = { vm.selectCandidateBin(it.id) },
                        tag = "sim-cand-picker",
                        modifier = Modifier.weight(1f)
                    )
                }

                HorizontalDivider(color = c.border)

                // What-If Conditions
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    itemVerticalAlignment = Alignment.CenterVertically
                ) {
                    val refBaro = comparison?.plant?.summary?.refBaroMbar ?: 1013.0
                    val refIat = comparison?.plant?.summary?.refIatC ?: 25.0
                    CompactParamField(
                        label = "Baro (mbar)",
                        value = state.baroText,
                        placeholder = fmt0(refBaro),
                        onValueChange = vm::onBaroTextChanged,
                        tag = "sim-baro-input",
                        modifier = Modifier.width(120.dp)
                    )
                    CompactParamField(
                        label = "IAT (°C)",
                        value = state.iatText,
                        placeholder = fmt0(refIat),
                        onValueChange = vm::onIatTextChanged,
                        tag = "sim-iat-input",
                        modifier = Modifier.width(100.dp)
                    )
                    CompactParamField(
                        label = "Inj Flow Ratio",
                        value = state.injRatioText,
                        placeholder = "1.00",
                        onValueChange = vm::onInjRatioTextChanged,
                        tag = "sim-inj-ratio-input",
                        modifier = Modifier.width(120.dp)
                    )
                    CompactParamField(
                        label = "Target Load %",
                        value = state.targetLoadText,
                        placeholder = "From BIN",
                        onValueChange = vm::onTargetLoadTextChanged,
                        tag = "sim-target-load-input",
                        modifier = Modifier.width(125.dp)
                    )

                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Kicker("GEAR")
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            for (g in state.availableGears) {
                                val sel = state.selectedGear == g
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(if (sel) tq.amber else tq.bg)
                                        .border(1.dp, if (sel) tq.amber else c.border, RoundedCornerShape(6.dp))
                                        .selectable(selected = sel, role = Role.RadioButton, onClick = { vm.selectGear(g) })
                                        .padding(horizontal = 10.dp, vertical = 6.dp)
                                        .testTag("sim-gear-$g")
                                ) {
                                    Text(
                                        gearOrdinal(g),
                                        style = ProjectType.small().copy(fontWeight = FontWeight.SemiBold),
                                        color = if (sel) tq.onAccent else c.text2,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }
                    }

                    if (state.supportsMapSwitching && comparison?.mapSwitchAvailable == true) {
                        val isEthanolBank = state.ds1MapSwitchLabel.startsWith("Ethanol", ignoreCase = true)
                        val activeBankName = if (isEthanolBank) "Ethanol" else "Gasoline"
                        val activeSlot = state.ds1MapSwitchLabel.substringAfterLast(' ').toIntOrNull()?.coerceIn(0, 9) ?: 0
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Kicker("DS1 map switch")
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                itemVerticalAlignment = Alignment.CenterVertically
                            ) {
                                TqSegmented(
                                    options = listOf("Gasoline", "Ethanol"),
                                    selected = activeBankName,
                                    onSelect = { vm.selectDs1MapSwitch("$it $activeSlot") },
                                    label = { if (it == "Ethanol") "Eth" else "Gas" },
                                    optionTag = { "sim-ds1-bank-${it.lowercase(Locale.ROOT)}" }
                                )
                                TqSegmented(
                                    options = (0..9).toList(),
                                    selected = activeSlot,
                                    onSelect = { vm.selectDs1MapSwitch("$activeBankName $it") },
                                    label = { "$it" },
                                    optionTag = { "sim-ds1-slot-$it" }
                                )
                            }
                        }
                    }
                }
            }
        }

        state.errorMessage?.let { err ->
            Text(
                "Simulation error: $err",
                color = c.bad,
                style = ProjectType.body(),
                modifier = Modifier.testTag("sim-error")
            )
        }

        if (state.isRunning && comparison == null) {
            Box(Modifier.fillMaxWidth().height(200.dp), contentAlignment = Alignment.Center) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = tq.amber)
                    Text("Calibrating engine plant and simulating 50 Hz WOT pull…", color = c.text2)
                }
            }
            return@Column
        }

        val cmp = comparison ?: return@Column

        val display = if (state.absoluteBoost) BoostDisplay.MBAR_ABSOLUTE else BoostDisplay.PSI_OVER_AMBIENT
        PullPlate(cmp, display)

        // ── Plant Calibration Warnings ───────────────────────────────────
        if (cmp.plant.summary.warnings.isNotEmpty()) {
            Plate(
                modifier = Modifier.fillMaxWidth().testTag("sim-plant-warnings"),
                variant = PlateVariant.Amber,
                contentPadding = PaddingValues(12.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Kicker("Plant calibration warnings", color = tq.warn)
                    for (warn in cmp.plant.summary.warnings) {
                        Text(
                            warn,
                            style = ProjectType.small(),
                            color = tq.warn
                        )
                    }
                }
            }
        }

        SimulatorCoverageCard(cmp)

        // ── Changed Maps Bar ─────────────────────────────────────────────
        if (cmp.mapChanges.isNotEmpty()) {
            Surface(
                color = c.plate,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth().border(1.dp, c.border, RoundedCornerShape(10.dp)).testTag("sim-changed-maps")
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Kicker("CALIBRATION DIFF (${cmp.mapChanges.size} MAP${if (cmp.mapChanges.size == 1) "" else "S"} CHANGED)")
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        for (chg in cmp.mapChanges) {
                            val sign = if (chg.maxSignedDelta >= 0) "+" else ""
                            val deltaStr = when {
                                chg.cellsChanged == 0 && chg.axesChanged -> "axes"
                                chg.totalCells == 0 -> ""
                                abs(chg.maxSignedDelta) < 0.001 -> String.format(Locale.ROOT, "%s%.6f%s", sign, chg.maxSignedDelta, chg.unit)
                                abs(chg.maxSignedDelta) < 1.0 -> String.format(Locale.ROOT, "%s%.3f%s", sign, chg.maxSignedDelta, chg.unit)
                                else -> String.format(Locale.ROOT, "%s%.1f%s", sign, chg.maxSignedDelta, chg.unit)
                            }
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(tq.violetFill)
                                    .border(1.dp, c.border, RoundedCornerShape(6.dp))
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    if (deltaStr.isEmpty()) chg.mapName else "${chg.mapName} ($deltaStr)",
                                    style = ProjectType.mono(),
                                    color = c.text
                                )
                            }
                        }
                    }
                }
            }
        }

        SimulatorChecks(state.checks, state.openedCheck, vm::toggleCheck)

        val prediction = state.prediction
        val from = baseChoice?.id?.removePrefix("rev-")?.toIntOrNull()
        if (prediction != null && from != null) {
            PredictionPlate(prediction, revLabel(from), "Draft", display)
        }

        // ── Executive KPI Delta Strip ────────────────────────────────────
        SimulatorKpiCards(cmp)

        // ── 4 Analysis Tabs ──────────────────────────────────────────────
        val tabs = listOf("Boost & Load", "Fueling & Trims", "Virtual Dyno", "Timing & Knock Risk")
        PrimaryTabRow(
            selectedTabIndex = state.selectedTab.coerceIn(0, tabs.lastIndex),
            containerColor = c.plate,
            contentColor = tq.amber
        ) {
            tabs.forEachIndexed { idx, title ->
                Tab(
                    selected = state.selectedTab == idx,
                    onClick = { vm.selectTab(idx) },
                    modifier = Modifier.testTag("sim-tab-$idx"),
                    text = {
                        Text(
                            title,
                            style = ProjectType.body().copy(
                                fontWeight = if (state.selectedTab == idx) FontWeight.SemiBold else FontWeight.Normal
                            ),
                            color = if (state.selectedTab == idx) tq.amber else c.text2
                        )
                    }
                )
            }
        }

        val measured = (state.accuracy as? AccuracyCheck.Done)?.accuracy
        when (state.selectedTab) {
            0 -> BoostAndLoadTab(cmp, measured)
            1 -> FuelingAndTrimsTab(cmp, measured)
            2 -> VirtualDynoTab(cmp)
            3 -> TimingAndKnockTab(cmp, measured)
        }
    }
}

// ── Executive KPI Delta Strip ────────────────────────────────────────────

@Composable
internal fun SimulatorKpiCards(cmp: BinComparisonResult) {
    val c = projectColors()
    val tq = TqTheme.colors
    val bm = cmp.baseResult.metrics
    val cm = cmp.candidateResult.metrics
    val defaulted = cmp.defaultedFigures()
    Row(
        modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Max),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        KpiDeltaCard(
            title = "PEAK BOOST",
            value = "${fmt0(cm.peakBoostMbar)} mbar",
            sub = "${fmt1(cm.peakBoostPsi)} PSI (base ${fmt0(bm.peakBoostMbar)})",
            delta = fmtSigned(cm.peakBoostMbar - bm.peakBoostMbar, 0, " mbar"),
            deltaColor = if (abs(cm.peakBoostMbar - bm.peakBoostMbar) < 15.0) c.text2 else tq.amber,
            tag = "sim-kpi-boost",
            modifier = Modifier.weight(1f).fillMaxHeight(),
            mark = { DefaultMark(defaulted, SimulatedFigure.BOOST) }
        )
        KpiDeltaCard(
            title = "PEAK LOAD",
            value = "${fmt1(cm.peakLoadPct)}%",
            sub = "Base ${fmt1(bm.peakLoadPct)}%",
            delta = fmtSigned(cm.peakLoadPct - bm.peakLoadPct, 1, "%"),
            deltaColor = if (cm.torqueCappedSteps > 0) c.bad else c.text2,
            tag = "sim-kpi-load",
            modifier = Modifier.weight(1f).fillMaxHeight(),
            mark = { DefaultMark(defaulted, SimulatedFigure.LOAD) }
        )
        KpiDeltaCard(
            title = "VIRTUAL DYNO",
            value = "${fmt0(cm.peakPowerHp)} HP",
            sub = "${fmt0(cm.peakTorqueNm)} Nm · ${fmt2(cm.pullTimeSec)}s pull",
            delta = fmtSigned(cm.peakPowerHp - bm.peakPowerHp, 0, " HP"),
            deltaColor = when {
                cm.peakPowerHp - bm.peakPowerHp >= 3.0 -> tq.lime
                cm.peakPowerHp - bm.peakPowerHp <= -3.0 -> c.bad
                else -> c.text2
            },
            tag = "sim-kpi-dyno",
            modifier = Modifier.weight(1f).fillMaxHeight(),
            mark = { DefaultMark(defaulted, SimulatedFigure.POWER, SimulatedFigure.TORQUE) }
        )
        KpiDeltaCard(
            title = "FUELING (STFT)",
            value = fmtSigned(cm.meanStftPct, 1, "%"),
            sub = "Max |trim| ${fmt1(cm.maxAbsStftPct)}% · base ${fmtSigned(bm.meanStftPct, 1, "%")}",
            delta = if (cm.worstLeanLambdaError > 0.04) "LEAN +${fmt3(cm.worstLeanLambdaError)}λ" else "On target",
            deltaColor = when {
                cm.worstLeanLambdaError > 0.04 || cm.maxAbsStftPct > 10.0 -> c.bad
                abs(cm.meanStftPct) < abs(bm.meanStftPct) - 1.0 -> tq.lime
                else -> tq.lime
            },
            tag = "sim-kpi-fuel",
            modifier = Modifier.weight(1f).fillMaxHeight(),
            mark = { DefaultMark(defaulted, SimulatedFigure.FUEL_TRIM, SimulatedFigure.LAMBDA) }
        )
        val highKr = cmp.knockAudit.count { it.level == KnockRiskLevel.HIGH }
        val modKr = cmp.knockAudit.count { it.level == KnockRiskLevel.MODERATE }
        KpiDeltaCard(
            title = "BOOST & KNOCK",
            value = if (highKr > 0) "$highKr HIGH KR" else "${fmt0(cm.maxOvershootMbar)} mbar OS",
            sub = "Chain: ${formatBottleneck(cmp.plant.platform, cm.dominantBottleneck)}",
            delta = if (highKr > 0) "$highKr high / $modKr mod cells" else "$modKr mod KR · ${cm.oscillationCount} osc",
            deltaColor = when {
                highKr > 0 || cm.maxOvershootMbar > 150.0 -> c.bad
                modKr > 0 || cm.maxOvershootMbar > 80.0 -> tq.amber
                else -> tq.lime
            },
            tag = "sim-kpi-safety",
            modifier = Modifier.weight(1f).fillMaxHeight(),
            mark = { DefaultMark(defaulted, SimulatedFigure.KNOCK, SimulatedFigure.BOOST) }
        )
    }
}

// ── Tab 1: Boost & Load ──────────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BoostAndLoadTab(cmp: BinComparisonResult, accuracy: HeldOutAccuracy? = null) {
    val c = projectColors()
    val tq = TqTheme.colors
    val base = cmp.baseResult.steps
    val cand = cmp.candidateResult.steps

    val defaulted = cmp.defaultedFigures()

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        ChartCard(
            "Relative Boost Pressure vs RPM (mbar)", Modifier.testTag("sim-chart-boost"),
            mark = { DefaultMark(defaulted, SimulatedFigure.BOOST) }
        ) {
            SimulatorSignalChart(
                series = listOf(
                    ChartSeries(
                        name = "Base Boost (${cmp.baseResult.calibrationLabel})",
                        points = base.map { it.rpm to it.relativeBoostMbar },
                        color = ChartBlue,
                        dashed = true
                    ),
                    ChartSeries(
                        name = "Candidate Boost (${cmp.candidateResult.calibrationLabel})",
                        points = cand.map { it.rpm to it.relativeBoostMbar },
                        color = tq.amber,
                        strokeWidth = 2.6f
                    ),
                    ChartSeries(
                        name = "Candidate Target (plsol)",
                        points = cand.map { it.rpm to (it.plsolMbar - cmp.candidateResult.conditions.baroMbar).coerceAtLeast(0.0) },
                        color = tq.lime,
                        dashed = true
                    )
                ),
                candidate = cand,
                signal = SimulatorSignal.BOOST,
                accuracy = accuracy,
                yAxisLabel = "Boost (mbar)"
            )
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            val wgdcTitle = if (cmp.plant.turbo.isExternalBoostControl) {
                "Wastegate Duty (0% — External/Fixed Boost) & KFLDIMX (%)"
            } else {
                "Wastegate Duty & KFLDIMX Limit (%)"
            }
            ChartCard(
                wgdcTitle, Modifier.weight(1f).testTag("sim-chart-wgdc"),
                mark = { DefaultMark(defaulted, SimulatedFigure.WASTEGATE_DUTY) }
            ) {
                SimulatorSignalChart(
                    series = listOf(
                        ChartSeries("Base WGDC", base.map { it.rpm to it.wgdcPct }, ChartBlue, dashed = true),
                        ChartSeries("Candidate WGDC", cand.map { it.rpm to it.wgdcPct }, tq.amber, strokeWidth = 2.5f),
                        ChartSeries("KFLDIMX I-Limit", cand.map { it.rpm to it.kfldimxLimitPct }, c.bad, dashed = true)
                    ),
                    candidate = cand,
                    signal = SimulatorSignal.DUTY,
                    accuracy = accuracy,
                    yAxisLabel = "WGDC %"
                )
            }
            ChartCard(
                "Engine Load: Requested vs Actual (%)", Modifier.weight(1f).testTag("sim-chart-load"),
                mark = { DefaultMark(defaulted, SimulatedFigure.LOAD) }
            ) {
                SimulatorSignalChart(
                    series = listOf(
                        ChartSeries("Base Actual Load", base.map { it.rpm to it.rlTruePct }, ChartBlue, dashed = true),
                        ChartSeries("Candidate Actual Load", cand.map { it.rpm to it.rlTruePct }, tq.amber, strokeWidth = 2.5f),
                        ChartSeries("Candidate rlsol", cand.map { it.rpm to it.rlsolPct }, tq.lime, dashed = true)
                    ),
                    candidate = cand,
                    signal = SimulatorSignal.LOAD,
                    accuracy = accuracy,
                    yAxisLabel = "Load %"
                )
            }
        }

        val cm = cmp.candidateResult.metrics
        Surface(
            color = c.plate,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth().border(1.dp, c.border, RoundedCornerShape(10.dp))
        ) {
            FlowRow(
                modifier = Modifier.padding(14.dp).fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    "Dominant Chain Bottleneck: ${formatBottleneck(cmp.plant.platform, cm.dominantBottleneck)}",
                    style = ProjectType.body(),
                    color = c.text,
                    modifier = Modifier.testTag("sim-dominant-bottleneck")
                )
                Text(
                    "Mean |Boost Error|: ${fmt0(cm.meanAbsBoostErrorMbar)} mbar · Max Overshoot: ${fmt0(cm.maxOvershootMbar)} mbar · I-Term Clamped: ${fmt0(cm.windupPctOfPull)}% · Oscillations: ${cm.oscillationCount}",
                    style = ProjectType.mono(),
                    color = c.text2,
                    modifier = Modifier.testTag("sim-boost-telemetry")
                )
            }
        }
    }
}

// ── Tab 2: Fueling & Trims ───────────────────────────────────────────────

@Composable
private fun FuelingAndTrimsTab(cmp: BinComparisonResult, accuracy: HeldOutAccuracy?) {
    val tq = TqTheme.colors
    val base = cmp.baseResult.steps
    val cand = cmp.candidateResult.steps

    val defaulted = cmp.defaultedFigures()

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        ChartCard(
            "Predicted Short-Term Fuel Trim (STFT %) vs RPM", Modifier.testTag("sim-chart-stft"),
            mark = { DefaultMark(defaulted, SimulatedFigure.FUEL_TRIM) }
        ) {
            SimulatorSignalChart(
                series = listOf(
                    ChartSeries("0% Target", cand.map { it.rpm to 0.0 }, tq.lime, dashed = true),
                    ChartSeries("Base STFT %", base.map { it.rpm to it.predictedStftPct }, ChartBlue, dashed = true),
                    ChartSeries("Candidate STFT %", cand.map { it.rpm to it.predictedStftPct }, tq.amber, strokeWidth = 2.6f)
                ),
                candidate = cand,
                signal = SimulatorSignal.TRIM,
                accuracy = accuracy,
                yAxisLabel = "STFT %"
            )
        }

        ChartCard(
            "Predicted WOT Lambda (Actual vs Target lamsbg_w)", Modifier.testTag("sim-chart-lambda"),
            mark = { DefaultMark(defaulted, SimulatedFigure.LAMBDA) }
        ) {
            SimulatorSignalChart(
                series = listOf(
                    ChartSeries("Target Lambda", cand.map { it.rpm to it.targetLambda }, tq.lime, dashed = true),
                    ChartSeries("Base Lambda", base.map { it.rpm to it.predictedLambda }, ChartBlue, dashed = true),
                    ChartSeries("Candidate Lambda", cand.map { it.rpm to it.predictedLambda }, tq.amber, strokeWidth = 2.6f)
                ),
                candidate = cand,
                signal = SimulatorSignal.LAMBDA,
                accuracy = accuracy,
                yAxisLabel = "Lambda (λ)"
            )
        }
    }
}

// ── Tab 3: Virtual Dyno ──────────────────────────────────────────────────

@Composable
private fun VirtualDynoTab(cmp: BinComparisonResult) {
    val c = projectColors()
    val tq = TqTheme.colors
    val base = cmp.baseResult.steps
    val cand = cmp.candidateResult.steps
    val bm = cmp.baseResult.metrics
    val cm = cmp.candidateResult.metrics

    val defaulted = cmp.defaultedFigures()

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        ChartCard(
            "Virtual Dyno — Predicted Power (HP) & Torque (Nm) vs RPM", Modifier.testTag("sim-chart-dyno"),
            mark = { DefaultMark(defaulted, SimulatedFigure.POWER, SimulatedFigure.TORQUE) }
        ) {
            SimulatorSignalChart(
                series = listOf(
                    ChartSeries("Base HP", base.map { it.rpm to it.powerHp }, ChartBlue, dashed = true),
                    ChartSeries("Candidate HP", cand.map { it.rpm to it.powerHp }, tq.amber, strokeWidth = 2.8f),
                    ChartSeries("Base Torque (Nm)", base.map { it.rpm to it.torqueNm }, ChartGreen, dashed = true),
                    ChartSeries("Candidate Torque (Nm)", cand.map { it.rpm to it.torqueNm }, tq.lime, strokeWidth = 2.4f)
                ),
                candidate = cand,
                signal = SimulatorSignal.DYNO,
                accuracy = null,
                yAxisLabel = "HP / Nm"
            )
        }

        Surface(
            color = c.plate,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth().border(1.dp, c.border, RoundedCornerShape(10.dp))
        ) {
            Row(
                Modifier.padding(14.dp).fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Kicker("BASE PULL (${gearOrdinal(cmp.baseResult.conditions.gear).uppercase(Locale.ROOT)} GEAR)")
                    Text(
                        "${fmt0(bm.peakPowerHp)} HP @ ${fmt0(bm.peakPowerRpm)} RPM · ${fmt0(bm.peakTorqueNm)} Nm @ ${fmt0(bm.peakTorqueRpm)} RPM · ${fmt2(bm.pullTimeSec)} s",
                        style = ProjectType.mono(),
                        color = c.text2
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp), horizontalAlignment = Alignment.End) {
                    Kicker("CANDIDATE PULL (${gearOrdinal(cmp.candidateResult.conditions.gear).uppercase(Locale.ROOT)} GEAR)")
                    Text(
                        "${fmt0(cm.peakPowerHp)} HP @ ${fmt0(cm.peakPowerRpm)} RPM · ${fmt0(cm.peakTorqueNm)} Nm @ ${fmt0(cm.peakTorqueRpm)} RPM · ${fmt2(cm.pullTimeSec)} s (${fmtSigned(cm.pullTimeSec - bm.pullTimeSec, 2, "s")})",
                        style = ProjectType.mono(),
                        color = c.text
                    )
                }
            }
        }
    }
}

// ── Tab 4: Timing & Knock Risk ───────────────────────────────────────────

@Composable
internal fun TimingAndKnockTab(cmp: BinComparisonResult, accuracy: HeldOutAccuracy?) {
    val c = projectColors()
    val tq = TqTheme.colors
    val base = cmp.baseResult.steps
    val cand = cmp.candidateResult.steps

    val defaulted = cmp.defaultedFigures()

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        ChartCard(
            "Ignition Advance vs RPM (°BTDC)", Modifier.testTag("sim-chart-timing"),
            mark = { DefaultMark(defaulted, SimulatedFigure.IGNITION) }
        ) {
            SimulatorSignalChart(
                series = listOf(
                    ChartSeries("KFZWOP (MBT Ref)", cand.map { it.rpm to it.optimalTimingDeg }, c.text3, dashed = true),
                    ChartSeries("Base ignition", base.map { it.rpm to it.actualTimingDeg }, ChartBlue, dashed = true),
                    ChartSeries("Candidate ignition", cand.map { it.rpm to it.actualTimingDeg }, tq.amber, strokeWidth = 2.6f)
                ),
                candidate = cand,
                signal = SimulatorSignal.IGNITION,
                accuracy = accuracy,
                yAxisLabel = "Timing (°BTDC)"
            )
        }

        Surface(
            color = c.plate,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth().border(1.dp, c.border, RoundedCornerShape(10.dp)).testTag("sim-knock-table")
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Kicker("EXPECTED KNOCK (CANDIDATE KFZW)")
                    DefaultMark(defaulted, SimulatedFigure.KNOCK)
                    cmp.candidateResult.knockHeldAsLogged.heldAsLoggedLabel()?.let {
                        TqChip(it, ChipKind.Neutral, small = true)
                    }
                }
                if (cmp.knockAudit.isEmpty()) {
                    Text(
                        "No KFZW cell where these logs lead to expect knock.",
                        style = ProjectType.body(),
                        color = tq.lime
                    )
                } else {
                    Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("RISK", style = ProjectType.mono(), color = c.text3, modifier = Modifier.width(86.dp))
                        Text("RPM", style = ProjectType.mono(), color = c.text3, modifier = Modifier.width(64.dp))
                        Text("LOAD", style = ProjectType.mono(), color = c.text3, modifier = Modifier.width(64.dp))
                        Text("TIMING", style = ProjectType.mono(), color = c.text3, modifier = Modifier.width(120.dp))
                        Text("LOG KR", style = ProjectType.mono(), color = c.text3, modifier = Modifier.width(68.dp))
                        Text("ASSESSMENT", style = ProjectType.mono(), color = c.text3, modifier = Modifier.weight(1f))
                    }
                    HorizontalDivider(color = c.border)
                    for (item in cmp.knockAudit.take(25)) {
                        val badgeColor = if (item.level == KnockRiskLevel.HIGH) c.bad else tq.amber
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 3.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                item.level.name,
                                style = ProjectType.mono().copy(fontWeight = FontWeight.Bold),
                                color = badgeColor,
                                modifier = Modifier.width(86.dp)
                            )
                            Text(fmt0(item.rpm), style = ProjectType.mono(), color = c.text, modifier = Modifier.width(64.dp))
                            Text("${fmt0(item.loadPct)}%", style = ProjectType.mono(), color = c.text, modifier = Modifier.width(64.dp))
                            Text(
                                "${fmt1(item.baseTimingDeg)}→${fmt1(item.draftTimingDeg)}° (${fmtSigned(item.timingDeltaDeg, 1, "°")})",
                                style = ProjectType.mono(),
                                color = c.text,
                                modifier = Modifier.width(120.dp)
                            )
                            Text(
                                "${fmt1(item.loggedMaxKrDeg)}°",
                                style = ProjectType.mono(),
                                color = if (item.loggedMaxKrDeg >= 1.5) c.bad else c.text2,
                                modifier = Modifier.width(68.dp)
                            )
                            Text(item.reason, style = ProjectType.small(), color = c.text2, modifier = Modifier.weight(1f))
                        }
                    }
                    if (cmp.knockAudit.size > 25) {
                        Text(
                            "Showing top 25 of ${cmp.knockAudit.size} flagged cells.",
                            style = ProjectType.small(),
                            color = c.text3
                        )
                    }
                }
            }
        }
    }
}

// ── Shared UI helpers ────────────────────────────────────────────────────

@Composable
private fun ChartCard(
    title: String,
    modifier: Modifier = Modifier,
    mark: @Composable () -> Unit = {},
    content: @Composable () -> Unit
) {
    val c = projectColors()
    Surface(
        color = c.plate,
        shape = RoundedCornerShape(10.dp),
        modifier = modifier.fillMaxWidth().border(1.dp, c.border, RoundedCornerShape(10.dp))
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = ProjectType.title(), color = c.text, modifier = Modifier.weight(1f, fill = false))
                mark()
            }
            Box(Modifier.fillMaxWidth().height(250.dp)) {
                content()
            }
        }
    }
}

/** How far off the simulator was on revisions it had not seen, or how well it fits these logs where that cannot be told. */
@Composable
private fun AccuracyBadge(summary: PlantCalibrationSummary, check: AccuracyCheck, tq: ui.theme.TqColors) {
    val c = projectColors()
    val fit = when {
        summary.totalSamples == 0 -> "No logs"
        summary.boostRmseMbar.isFinite() -> "Boost RMSE ${fmt0(summary.boostRmseMbar)} mbar on these logs"
        else -> "No full-throttle pull in these logs"
    }
    val (text, color) = when (check) {
        is AccuracyCheck.Done -> with(check.accuracy) {
            val pullTime = pullTimeErrorSec?.let { " · time ±${fmt2(it)} s" }.orEmpty()
            // Without a logged load there is no load figure, which is not a figure of NaN.
            val load = if (loadErrorPct.isFinite()) " · load ±${fmt1(loadErrorPct)}%" else ""
            "Past revisions: boost ±${fmt0(boostErrorMbar)} mbar$load$pullTime" to
                if (boostErrorMbar < unchangedBoostErrorMbar && !(loadErrorPct >= unchangedLoadErrorPct)) tq.lime else tq.amber
        }
        AccuracyCheck.Running -> "$fit · checking past revisions" to c.text3
        AccuracyCheck.NotPossible -> "$fit · not checked on other revisions" to c.text3
        is AccuracyCheck.Failed -> "$fit · check failed: ${check.reason}" to tq.amber
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(c.plate)
            .border(1.dp, color.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag("sim-plant-status"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text, style = ProjectType.mono(), color = color)
        if (check is AccuracyCheck.Done) with(check.accuracy) {
            InfoTooltip(
                "Past revisions",
                "Median over $pulls pulls of ${revisions.joinToString(", ") { revLabel(it) }}, each predicted from the revisions before it. " +
                    "Expecting no change is off by ${fmt0(unchangedBoostErrorMbar)} mbar" +
                    if (unchangedLoadErrorPct.isFinite()) " and ${fmt1(unchangedLoadErrorPct)}%." else "."
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KpiDeltaCard(
    title: String,
    value: String,
    sub: String,
    delta: String,
    deltaColor: Color,
    tag: String,
    modifier: Modifier = Modifier,
    mark: @Composable () -> Unit = {}
) {
    val c = projectColors()
    Surface(
        color = c.plate,
        shape = RoundedCornerShape(10.dp),
        modifier = modifier.border(1.dp, c.border, RoundedCornerShape(10.dp)).testTag(tag)
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            // The mark wraps under the title on a narrow card instead of squeezing it.
            // As high as the mark, so that figures line up across marked and unmarked cards.
            FlowRow(
                modifier = Modifier.heightIn(min = 18.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Kicker(title, Modifier.align(Alignment.CenterVertically))
                mark()
            }
            Text(
                value,
                style = ProjectType.title().copy(fontWeight = FontWeight.Bold),
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(delta, style = ProjectType.mono().copy(fontWeight = FontWeight.SemiBold), color = deltaColor, maxLines = 1)
            Text(sub, style = ProjectType.small(), color = c.text3, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun RevisionDropdown(
    label: String,
    choices: List<SimulationBinChoice>,
    selected: SimulationBinChoice?,
    onSelect: (SimulationBinChoice) -> Unit,
    tag: String,
    modifier: Modifier = Modifier
) {
    val c = projectColors()
    var expanded by remember { mutableStateOf(false) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Kicker(label)
        Box {
            OutlinedButton(
                onClick = { if (choices.isNotEmpty()) expanded = true },
                modifier = Modifier.fillMaxWidth().testTag(tag),
                shape = RoundedCornerShape(8.dp)
            ) {
                Text(
                    selected?.label ?: "No BIN loaded",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = c.text,
                    modifier = Modifier.weight(1f)
                )
                Text("▾", color = c.text2)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                for (choice in choices) {
                    DropdownMenuItem(
                        text = { Text(choice.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        onClick = {
                            onSelect(choice)
                            expanded = false
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactParamField(
    label: String,
    value: String,
    placeholder: String,
    onValueChange: (String) -> Unit,
    tag: String,
    modifier: Modifier = Modifier
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, maxLines = 1) },
        placeholder = { Text(placeholder, maxLines = 1) },
        singleLine = true,
        modifier = modifier.testTag(tag),
        textStyle = ProjectType.mono()
    )
}

private fun formatBottleneck(platform: EcuPlatform, src: Me7Simulator.ErrorSource): String =
    EcuModules.forPlatform(platform).simulator.formatBottleneck(src)

private fun fmt0(v: Double): String = if (v.isFinite()) String.format(Locale.ROOT, "%.0f", v) else "—"
private fun fmt1(v: Double): String = if (v.isFinite()) String.format(Locale.ROOT, "%.1f", v) else "—"
private fun fmt2(v: Double): String = if (v.isFinite()) String.format(Locale.ROOT, "%.2f", v) else "—"
private fun fmt3(v: Double): String = if (v.isFinite()) String.format(Locale.ROOT, "%.3f", v) else "—"
private fun fmtSigned(v: Double, decimals: Int, suffix: String = ""): String {
    if (!v.isFinite()) return "—"
    val sign = if (v >= 0.0) "+" else ""
    return String.format(Locale.ROOT, "%s%.${decimals}f%s", sign, v, suffix)
}

internal fun gearOrdinal(gear: Int): String = when (gear) {
    1 -> "1st"
    2 -> "2nd"
    3 -> "3rd"
    else -> "${gear}th"
}
