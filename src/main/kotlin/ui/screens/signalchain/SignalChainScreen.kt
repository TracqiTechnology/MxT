package ui.screens.signalchain

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import di.rememberCalibrationRepository
import di.rememberSignalChainViewModel
import di.rememberTorqueTimingViewModel
import domain.model.optimizer.SignalChain
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqLink
import ui.components.tq.TqShapes
import ui.navigation.label
import ui.components.tq.TqPillField
import ui.components.tq.TqQuietLink
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ui.navigation.groupOf
import ui.navigation.CarSection
import ui.navigation.LocalNavigationState
import ui.navigation.currentEcuModule
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.screens.torquetiming.TorqueTimingViewModel

import ui.theme.TqTheme
import java.util.Locale

/**
 * `Boost -> Signal Chain`: the load reached of the target, the steps between them with the share of rows each gets
 * right, what to fix first, and the limits the logs hit.
 */
@Composable
fun SignalChainScreen(viewModel: SignalChainViewModel? = null, torqueViewModel: TorqueTimingViewModel? = null) {
    val torque = torqueViewModel ?: rememberTorqueTimingViewModel()
    val vm = viewModel ?: rememberSignalChainViewModel()
    val state by vm.uiState.collectAsState()
    val toolLogs = rememberToolLogs(LogTool.OPTIMIZER)
    LaunchedEffect(toolLogs?.signature, toolLogs?.files, toolLogs?.label) {
        vm.onLogsChanged(toolLogs?.let { SignalChainLogs(it.signature, it.selection, it.files, it.label) })
    }

    val chain = (state.outcome as? SignalChain.Outcome.Ready)?.chain
    var shownRows by remember(chain) { mutableStateOf<SignalChain.LinkId?>(null) }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp).testTag("signalchain-screen"),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        toolLogs?.let {
            ToolLogsBar(it, facts = chain?.let { c -> "${grouped(c.wotRows)} WOT rows" })
        }
        state.problem?.let {
            Text(it, style = TqTheme.typography.bodyMedium, color = TqTheme.colors.coral,
                modifier = Modifier.testTag("sc-log-problem"))
        }
        if (state.analysing) {
            CircularProgressIndicator(
                color = TqTheme.colors.violet,
                modifier = Modifier.width(24.dp).height(24.dp).testTag("sc-analysing"),
            )
        }

        val outcome = state.outcome
        val shape = chain ?: state.structure
        val empty = when {
            outcome is SignalChain.Outcome.NoData -> "No row reached WOT"
            chain != null || state.analysing || state.problem != null -> null
            toolLogs == null || toolLogs.files.isNotEmpty() -> null
            toolLogs.sameEcuAvailable.values.all { it.isEmpty() } -> "No logs yet"
            else -> "No logs selected"
        }
        if (shape == null) {
            (outcome as? SignalChain.Outcome.Unsupported)?.let {
                Text(it.reason, style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text)
            }
        } else {
            ChainPlate(
                shape, state, empty, shownRows, onShowRows = { shownRows = if (shownRows == it) null else it }, vm,
                // Following the torque link takes its calculated KFMIOP along.
                onOpenStep = { if (it == SignalChain.LinkId.TORQUE) state.kfmiop?.let(torque::takeSignalChainKfmiop) },
            )
        }
        chain?.links?.firstOrNull { it.id == shownRows }?.let { RowsPlate(it) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChainPlate(
    chain: SignalChain.Chain,
    state: SignalChainUiState,
    empty: String?,
    shownRows: SignalChain.LinkId?,
    onShowRows: (SignalChain.LinkId) -> Unit,
    vm: SignalChainViewModel,
    onOpenStep: (SignalChain.LinkId) -> Unit,
) {
    val colors = TqTheme.colors
    Plate(modifier = Modifier.fillMaxWidth(), contentPadding = androidx.compose.foundation.layout.PaddingValues(24.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            chain.headline?.let {
                Text(it.text, style = TqTheme.typography.titleMedium, color = colors.text,
                    modifier = Modifier.testTag("sc-headline"))
            }
            empty?.let {
                Text(it, style = TqTheme.typography.bodyMedium, color = colors.text2,
                    modifier = Modifier.testTag("sc-empty"))
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                chain.nodes.forEachIndexed { index, node ->
                    NodeLabel(node, index)
                    when (val step = chain.steps.getOrNull(index)) {
                        is SignalChain.Step.Checked -> LinkCard(
                            step.link, loaded = chain.wotRows > 0, rowsShown = step.link.id == shownRows,
                            onShowRows = { onShowRows(step.link.id) },
                            onOpenStep = { onOpenStep(step.link.id) },
                        )
                        SignalChain.Step.Adapted -> Adapted(index)
                        null -> Unit
                    }
                }
            }
            Limits(chain.limits.filterNot { it.ok })
            Setup(state, vm)
        }
    }
}

@Composable
private fun NodeLabel(node: SignalChain.Node, index: Int) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.widthIn(min = 64.dp)) {
        Text(node.signal, style = TqTheme.typography.labelLarge, color = TqTheme.colors.text,
            modifier = Modifier.testTag("sc-node-$index"))
        Text(node.role, style = TqTheme.typography.labelSmall, color = TqTheme.colors.text3)
    }
}

@Composable
private fun Adapted(index: Int) {
    val color = TqTheme.colors.text3
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.testTag("sc-adapted-$index")) {
        Canvas(Modifier.width(96.dp).height(12.dp)) {
            drawLine(
                color, Offset(0f, size.height / 2), Offset(size.width, size.height / 2), strokeWidth = density,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(4 * density, 4 * density)),
            )
        }
        Kicker("Adapted")
    }
}

/** The step that owns [link]'s maps. */
private fun stepOf(link: SignalChain.LinkId): CalibrationStepId = when (link) {
    SignalChain.LinkId.TORQUE -> CalibrationStepId.TORQUE_TIMING
    SignalChain.LinkId.PLSOL, SignalChain.LinkId.VE -> CalibrationStepId.VE_MODEL
    SignalChain.LinkId.BOOST -> CalibrationStepId.BOOST_CONTROL
}

/** Opens [step] where the car offers it; null where it does not, so nothing leads to a page that is not there. */
@Composable
private fun opener(step: CalibrationStepId): (() -> Unit)? {
    val navigation = LocalNavigationState.current ?: return null
    val workflow = currentEcuModule().workflow
    val calibration by rememberCalibrationRepository().state.collectAsState()
    val offered = workflow.groupOf(step) != null && workflow.offersStep(step, calibration.tables)
    return if (offered) { { navigation.openStep(step) } } else null
}

@Composable
private fun LinkCard(
    link: SignalChain.Link,
    loaded: Boolean,
    rowsShown: Boolean,
    onShowRows: () -> Unit,
    onOpenStep: () -> Unit,
) {
    val colors = TqTheme.colors
    val accent = when (link.kicker) {
        SignalChain.Kicker.FIX_FIRST -> colors.coral
        SignalChain.Kicker.THEN -> colors.amber
        null -> colors.lime
    }
    val step = stepOf(link.id)
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Plate(
            modifier = Modifier.width(200.dp)
                .then(
                    if (link.kicker == SignalChain.Kicker.FIX_FIRST) Modifier.border(1.dp, colors.coral, TqShapes.Plate)
                    else Modifier
                )
                .testTag("sc-link-${link.id.name}"),
            onClick = opener(step)?.let { open -> { onOpenStep(); open() } },
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                // A card without a kicker keeps the line, so the titles stay level.
                Kicker(
                    when (link.kicker) {
                        SignalChain.Kicker.FIX_FIRST -> "Fix first"
                        SignalChain.Kicker.THEN -> "Then"
                        null -> " "
                    },
                    color = accent, modifier = Modifier.testTag("sc-kicker-${link.id.name}"),
                )
                Text(step.label, style = TqTheme.typography.titleMedium, color = colors.text)
                Text(link.maps.joinToString(" · "), style = TqTheme.typography.labelSmall, color = colors.text2)
                if (link.totalRows > 0) {
                    Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(colors.line)) {
                        Box(
                            Modifier.fillMaxHeight()
                                .fillMaxWidth((link.okPercent / 100.0).toFloat().coerceIn(0f, 1f))
                                .background(accent)
                        )
                    }
                    Text(
                        "${link.okPercentShown} % of ${grouped(link.totalRows)} rows OK",
                        style = TqTheme.typography.labelMedium, color = colors.text,
                        modifier = Modifier.testTag("sc-ok-${link.id.name}"),
                    )
                } else if (loaded || link.unavailable != null) {
                    Text(
                        link.unavailable ?: "No rows to check",
                        style = TqTheme.typography.labelMedium, color = colors.text2,
                        modifier = Modifier.testTag("sc-ok-${link.id.name}"),
                    )
                }
            }
        }
        if (loaded && link.unavailable == null && link.totalRows > 0) {
            TqQuietLink(
                if (rowsShown) "Hide rows" else "Show rows", onClick = onShowRows,
                modifier = Modifier.testTag("sc-rows-${link.id.name}"),
            )
        }
    }
}

/** What a link's figure is made of: what was counted, and requested against actual over engine speed. */
@Composable
private fun RowsPlate(link: SignalChain.Link) {
    val colors = TqTheme.colors
    Plate(modifier = Modifier.fillMaxWidth().testTag("sc-rows-plate")) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(link.finding, style = TqTheme.typography.bodyMedium, color = colors.text,
                modifier = Modifier.testTag("sc-finding"))
            LineChart(
                series = link.series.map {
                    if (it.reference) ChartSeries(
                        it.name, it.points, colors.text2, showLine = it.line, showPoints = !it.line, dashed = it.line
                    ) else ChartSeries(it.name, it.points, colors.violet, showLine = false, showPoints = true)
                },
                xAxisLabel = "RPM", yAxisLabel = link.unit,
                modifier = Modifier.fillMaxWidth().height(300.dp),
            )
        }
    }
}

/** Where a limit is dealt with, the first of these the car offers. */
private fun stepsFor(kind: SignalChain.LimitKind): List<CalibrationStepId> = when (kind) {
    SignalChain.LimitKind.MAF, SignalChain.LimitKind.MAF_VOLTAGE ->
        listOf(CalibrationStepId.OPEN_LOOP, CalibrationStepId.CLOSED_LOOP, CalibrationStepId.FUEL_TRIM)
    SignalChain.LimitKind.INJECTORS -> listOf(CalibrationStepId.INJECTORS)
    SignalChain.LimitKind.DIRECT_INJECTORS -> listOf(CalibrationStepId.PFI_SHARE, CalibrationStepId.INJECTORS)
    SignalChain.LimitKind.TURBO -> listOf(CalibrationStepId.BOOST_CONTROL)
    SignalChain.LimitKind.MAP_SENSOR -> listOf(CalibrationStepId.MAP_SENSOR)
    SignalChain.LimitKind.THROTTLE -> listOf(CalibrationStepId.THROTTLE_HANDOFF)
    SignalChain.LimitKind.BOOST_CEILING -> listOf(CalibrationStepId.BOOST_REQUEST)
    SignalChain.LimitKind.LEAN -> listOf(CalibrationStepId.OPEN_LOOP, CalibrationStepId.FUEL_TRIM)
}

@Composable
private fun Limits(limits: List<SignalChain.Limit>) {
    if (limits.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        limits.forEachIndexed { index, limit ->
            var open: (() -> Unit)? = null
            var label = ""
            for (step in stepsFor(limit.kind)) {
                val found = opener(step) ?: continue
                open = found
                label = step.label
                break
            }
            Warning(limit.message, "sc-limit-$index", label.takeIf { open != null }, open)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Warning(message: String, tag: String, action: String?, onAction: (() -> Unit)?) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        StatusDot(StatusKind.Warn)
        Text(message, style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text2, modifier = Modifier.testTag(tag))
        if (action != null && onAction != null) TqLink(action, onClick = onAction, modifier = Modifier.testTag("$tag-link"))
    }
}

/** What the definition or Setup lacks for the chain. */
@Composable
private fun Setup(state: SignalChainUiState, vm: SignalChainViewModel) {
    val navigation = LocalNavigationState.current
    val open: (() -> Unit)? = navigation?.let { { it.openCarSection(CarSection.Setup) } }
    val chain = (state.outcome as? SignalChain.Outcome.Ready)?.chain
    val noTarget = chain?.headline != null && chain.headline?.target == null
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        state.missingMaps.forEach { map ->
            Warning("$map is not in this definition", "sc-missing-$map", "Open Setup", open)
        }
        if (noTarget) Warning("LDRXN is not in this definition", "sc-missing-LDRXN", "Open Setup", open)
        if (state.kfurlDefinedTwice) {
            Warning("KFURL is defined twice and none is assigned", "sc-kfurl-twice", "Open Setup", open)
        }
        state.typedKfurl?.let { text ->
            Warning("KFURL is not in this definition", "sc-missing-KFURL", "Open Setup", open)
            TqPillField(value = text, onValueChange = vm::onKfurlChanged, modifier = Modifier.width(120.dp).testTag("sc-kfurl"))
        }
    }
}

private fun grouped(count: Int): String = String.format(Locale.ROOT, "%,d", count)
