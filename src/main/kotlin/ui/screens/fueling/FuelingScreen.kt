package ui.screens.fueling

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import data.project.draft.WriteTarget
import di.rememberFuelingViewModel
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.OriginalAndCalculated
import ui.components.PageWithWriteBand
import ui.components.WriteBand
import ui.components.WriteBandValue
import ui.components.rememberWriteTarget
import ui.components.sampleCountColorProvider
import ui.components.tq.Plate
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPillField
import ui.components.tq.TqSwitch
import ui.components.tq.TqViewPills
import ui.screens.krkte.KrkteScreen
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogs
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.MxtDimens
import ui.theme.TqTheme
import java.util.Locale
import kotlin.math.abs

@Composable
fun FuelingScreen(viewModel: FuelingViewModel? = null) {
    val vm = viewModel ?: rememberFuelingViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()

    var selectedTab by remember { mutableStateOf<String?>(null) }
    val tabTitles = state.tabTitles
    val activeTab = selectedTab?.takeIf { it in tabTitles } ?: state.primaryTabLabel

    // Compose-clock auto-dismiss for write-success toasts
    LaunchedEffect(state.tvubWriteOutcome) {
        if (state.tvubWriteOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearTvubSuccessOutcome()
        }
    }
    LaunchedEffect(state.teminWriteOutcome) {
        if (state.teminWriteOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearTeminSuccessOutcome()
        }
    }
    LaunchedEffect(state.fkkvsWriteOutcome) {
        if (state.fkkvsWriteOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearFkkvsSuccessOutcome()
        }
    }

    val fkkvsTabActive = activeTab == "FKKVS"
    val selectedLogs = if (fkkvsTabActive) rememberToolLogs(LogTool.FKKVS) else null
    val toolLogs = if (fkkvsTabActive && state.fkkvsDraftFuelDiffers) {
        rememberToolLogs(LogTool.FKKVS, draftFuelDiffers = true)
    } else selectedLogs

    val manualFkkvsFiles = selectedLogs?.takeIf { it.customised }?.let { selection ->
        selection.logs.filter { it.id !in selection.autoImportedIds }.map { it.file }.toSet()
    }.orEmpty()
    LaunchedEffect(vm, fkkvsTabActive, selectedLogs?.signature, manualFkkvsFiles) {
        if (fkkvsTabActive) vm.refreshFkkvsAnalysis(selectedLogs?.files.orEmpty(), manualFkkvsFiles)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            TqViewPills(
                views = tabTitles,
                selected = activeTab,
                onSelect = { selectedTab = it },
                optionTag = { "fueling-tab-${it.lowercase(Locale.ROOT)}" },
            )
            if (fkkvsTabActive && toolLogs != null) {
                Spacer(Modifier.width(16.dp))
                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    ToolLogsBar(logs = toolLogs, facts = null)
                }
            }
        }

        when (activeTab) {
            "TVUB" -> TvubView(state, writeTarget, vm)
            "TEMIN" -> TeminView(state, writeTarget, vm)
            "FKKVS" -> TqFkkvsView(state, writeTarget, toolLogs, vm)
            else -> KrkteScreen()
        }
    }

    state.pendingWrite?.let { pending ->
        AlertDialog(
            onDismissRequest = { vm.dismissWrite() },
            title = { Text(pending.title) },
            text = { Text(pending.message) },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = { vm.confirmWrite() }
                ) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissWrite() }) { Text("No") }
            }
        )
    }
}

private fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

@Composable
private fun TvubView(state: FuelingUiState, target: WriteTarget, vm: FuelingViewModel) {
    val definition = state.tvubPair?.first ?: return
    val curve = state.tvubCurve ?: return
    PageWithWriteBand(band = {
        WriteBand(
            title = "TVUB",
            what = "TVUB",
            target = target,
            onWrite = { vm.requestTvubWrite(target) },
            alwaysWrite = true,
            reason = state.tvubWriteReason,
            status = state.tvubWriteOutcome.toWriteStatus(),
            controls = {
                if (!curve.hasVoltageAxis && state.tvubWriteReason == null) {
                    Text(TVUB_AXIS_REASON, style = TqTheme.typography.bodySmall, color = TqTheme.colors.warn)
                }
            },
            modifier = Modifier.testTag("fueling-write-tvub"),
        )
    }) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(MxtDimens.space6),
            verticalArrangement = Arrangement.spacedBy(MxtDimens.space4),
        ) {
            Plate {
                InjectorField(
                    value = state.tvubText,
                    onValueChange = vm::updateTvubAt14V,
                    label = "Dead time at 14 V (ms)",
                    modifier = Modifier.widthIn(max = MxtDimens.sizeRail),
                    fieldTag = "fueling-tvub-input",
                )
            }
            Plate(modifier = Modifier.fillMaxWidth()) {
                OriginalAndCalculated(
                    name = "TVUB",
                    original = curve.original,
                    calculated = curve.proposed.takeUnless { state.tvubInputInvalid },
                    onEdited = vm::editTvub,
                    onReset = if (curve.edits != null) vm::resetTvubEdits else null,
                    edits = curve.edits,
                    onTyping = vm::typeTvubCell,
                    tag = "tvub",
                    modifier = Modifier.fillMaxWidth().heightIn(min = MxtDimens.sizeRowTall),
                    decimals = definition.zAxis.decimalPl.coerceAtLeast(3),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TeminView(state: FuelingUiState, target: WriteTarget, vm: FuelingViewModel) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    val recommendation = state.teminRecommendation
    val batch = state.teminBatch
    val title = batch.joinToString(" · ") { it.first.tableName }.ifEmpty { "TEMIN" }
    PageWithWriteBand(band = {
        WriteBand(
            title = title,
            what = if (batch.size > 1) "${batch.size} maps" else title,
            target = target,
            onWrite = { vm.requestTeminWrite(target) },
            alwaysWrite = true,
            reason = state.teminWriteReason,
            status = state.teminWriteOutcome.toWriteStatus(),
            values = batch.map { (definition, map) ->
                val before = if (definition == state.teminPair?.first) state.currentTeminMs else state.currentTeminVaMs
                WriteBandValue(
                    label = definition.tableName,
                    before = before?.let(::formatMs),
                    after = formatMs(map.zAxis[0][0]),
                    unit = "ms",
                )
            },
            modifier = Modifier.testTag("fueling-write-temin"),
        )
    }) {
        Plate(
            modifier = Modifier.fillMaxWidth().padding(MxtDimens.space6).testTag("fueling-temin-card"),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(MxtDimens.space3)) {
                if (recommendation != null) {
                    Text("Injection time at idle  ${formatMs(recommendation.estimatedIdleTeMs)} ms", style = type.monoNumbers, color = colors.text2)
                    recommendation.warning?.let { Text(it, style = type.bodySmall, color = colors.warn) }
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(MxtDimens.space3),
                    verticalArrangement = Arrangement.spacedBy(MxtDimens.space2),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    InjectorField(state.idleLoadText, vm::updateIdleLoadText, "Idle load (%)",
                        modifier = Modifier.widthIn(max = MxtDimens.sizeRail))
                    InjectorField(state.targetTeminText, vm::updateTargetTeminText, "Target TEMIN (ms)",
                        modifier = Modifier.widthIn(max = MxtDimens.sizeRail), fieldTag = "fueling-temin-input")
                    if (recommendation != null) {
                        TqOutlineButton(
                            text = "Use suggested ${formatMs(recommendation.recommendedTeminMs)} ms",
                            onClick = vm::applySuggestedTemin,
                            size = TqButtonSize.MEDIUM,
                        )
                    }
                    if (state.teminVaPair != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MxtDimens.space2),
                        ) {
                            TqSwitch(
                                checked = state.alsoWriteTeminVa,
                                onCheckedChange = vm::setAlsoWriteTeminVa,
                                modifier = Modifier.semantics { contentDescription = "Also update TEMINVA" },
                            )
                            Text("Also update TEMINVA", style = type.bodySmall, color = colors.text)
                        }
                    }
                }
            }
        }
    }
}

private fun formatMs(value: Double): String = String.format(Locale.ROOT, "%.3f", value)

@Composable
private fun InjectorField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    fieldTag: String? = null,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(MxtDimens.space1)) {
        Text(label, style = TqTheme.typography.labelSmall, color = TqTheme.colors.text2)
        TqPillField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth()
                .then(if (fieldTag != null) Modifier.testTag(fieldTag) else Modifier)
                .semantics { contentDescription = label },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TqFkkvsView(
    state: FuelingUiState,
    writeTarget: WriteTarget,
    toolLogs: ToolLogs?,
    vm: FuelingViewModel,
) {
    val tq = TqTheme.colors
    val (definition, baseMap) = state.fkkvsPair ?: return

    PageWithWriteBand(
        band = {
            WriteBand(
                title = "FKKVS",
                what = "FKKVS",
                target = writeTarget,
                onWrite = { vm.requestFkkvsWrite(writeTarget) },
                alwaysWrite = true,
                reason = state.fkkvsWriteReason,
                status = state.fkkvsWriteOutcome.toWriteStatus(),
                modifier = Modifier.testTag("fkkvs-write-band"),
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Plate(modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        InjectorField(
                            value = state.fkkvsMinSamplesText,
                            onValueChange = { vm.updateFkkvsMinSamples(it) },
                            label = "Min Samples/Cell",
                            modifier = Modifier.width(190.dp),
                        )
                        InjectorField(
                            value = state.fkkvsThresholdText,
                            onValueChange = { vm.updateFkkvsThreshold(it) },
                            label = "Threshold (±%)",
                            modifier = Modifier.width(170.dp),
                        )
                        InjectorField(
                            value = state.fkkvsDampingText,
                            onValueChange = { vm.updateFkkvsDamping(it) },
                            label = "Damping (0.1–1.0)",
                            modifier = Modifier.width(190.dp),
                        )
                    }
                    // Fixed-height progress slot so loading never shifts controls.
                    Box(modifier = Modifier.fillMaxWidth().height(4.dp)) {
                        if (state.isAnalyzingFkkvs) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxSize())
                        }
                    }
                    state.fkkvsAnalysis?.warnings?.forEach { note ->
                        Text(
                            text = note,
                            style = TqTheme.typography.bodySmall,
                            color = tq.text2,
                            modifier = Modifier.testTag("fkkvs-summary"),
                        )
                    }
                }
            }

            val effective = state.effectiveFkkvs
            val logState = toolLogs?.takeIf { it.logs.isEmpty() }?.label
            if (logState != null) {
                Plate(modifier = Modifier.fillMaxWidth()) {
                    Text(logState, style = TqTheme.typography.bodyMedium, color = tq.text2)
                }
            }
            Plate(modifier = Modifier.fillMaxWidth()) {
                OriginalAndCalculated(
                    name = "FKKVS",
                    original = baseMap,
                    calculated = effective,
                    onEdited = vm::editFkkvs,
                    onMapPasted = vm::pasteFkkvs,
                    onReset = if (state.editedFkkvs != null) vm::resetEditedFkkvs else null,
                    tag = "fkkvs",
                    onTyping = vm::typeFkkvsCell,
                    modifier = Modifier.fillMaxWidth().height(440.dp),
                    decimals = definition.zAxis.decimalPl.coerceAtLeast(3),
                    cellColorProvider = sampleCountColorProvider(state.fkkvsAnalysis?.sampleCounts, tq),
                    ringed = { r, c ->
                        val orig = baseMap.zAxis.getOrNull(r)?.getOrNull(c)
                        val next = effective?.zAxis?.getOrNull(r)?.getOrNull(c)
                        orig != null && next != null && abs(next - orig) > 1e-4
                    },
                )
            }
        }
    }
}
