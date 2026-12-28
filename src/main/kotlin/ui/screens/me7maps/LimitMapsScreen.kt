package ui.screens.me7maps

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import di.rememberMe7ProtectionViewModel
import domain.model.me7.Hack5120Mode
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.MapTable
import ui.components.PageWithWriteBand
import ui.components.WriteBand
import ui.components.WriteStatusLine
import ui.components.rememberWriteTarget
import ui.components.tq.Plate
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPillField
import ui.components.tq.TqViewPills
import ui.navigation.CarSection
import ui.navigation.LocalNavigationState
import ui.theme.TqTheme
import java.util.Locale
import kotlin.math.abs

/**
 * `Tools -> Limit Maps` raw editor for the ME7 boost protection and WOT fueling tables
 * that do not yet have dedicated calculators (`KFDLULS`, `LDRQ0DY`, `LDRQ1DY`, `LDRQ1ST`,
 * `LDRQ0S`, `KFLDRQ2`, `LAMFA`, `KFLBTS`, `TABGBTS`).
 *
 * `LDRXN`/`LDRXNZK`/`KFLDHBN` are written on `Boost -> Boost Request`, `DSLGRAD`/`DSLOFS` live on
 * `Air Model -> MAP Sensor`, `KFTARX` on `Boost -> Intake Temp`, and `KFMIZUFIL` on `Torque & Timing`.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LimitMapsScreen(viewModel: Me7ProtectionViewModel? = null) {
    val vm = viewModel ?: rememberMe7ProtectionViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()
    val nav = LocalNavigationState.current

    LaunchedEffect(state.protectionEditor.writeOutcome) {
        if (state.protectionEditor.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearEditorSuccessOutcome(isFuelingGroup = false)
        }
    }
    LaunchedEffect(state.fuelingEditor.writeOutcome) {
        if (state.fuelingEditor.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearEditorSuccessOutcome(isFuelingGroup = true)
        }
    }

    val isFuelingGroup = state.selectedLimitGroup == LimitMapsGroup.FUELING
    val group = if (isFuelingGroup) state.fuelingEditor else state.protectionEditor
    val testTagPrefix = if (isFuelingGroup) "me7-fuelmap" else "me7-prot"
    val activePair = group.activePair
    val editedMap = group.editedMap
    val colors = TqTheme.colors

    val refusalReason = when {
        !state.binLoaded -> "No BIN loaded"
        activePair == null || editedMap == null -> "${group.selectedSpec.key} is not in this definition"
        !group.validScalar -> "Enter a valid number"
        else -> null
    }

    // Half a count: closer than that, the value encodes as the file already has it.
    val cellTol = activePair?.first?.zAxis?.let { (Hack5120Mode.linearSlope(it) ?: 1e-6) * 0.5 } ?: 0.0
    fun differs(r: Int, c: Int): Boolean {
        val orig = activePair?.second?.zAxis?.getOrNull(r)?.getOrNull(c)
        val cur = editedMap?.zAxis?.getOrNull(r)?.getOrNull(c)
        return orig != null && cur != null && abs(cur - orig) > cellTol
    }
    val changed = editedMap?.zAxis.orEmpty().withIndex().any { (r, row) -> row.indices.any { c -> differs(r, c) } }

    PageWithWriteBand(
        modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 16.dp).testTag("limit-maps-screen"),
        band = {
            WriteBand(
                title = activePair?.first?.tableName ?: group.selectedSpec.displayTitle,
                what = activePair?.first?.tableName ?: group.selectedSpec.key,
                target = writeTarget,
                onWrite = { vm.requestTableWrite(isFuelingGroup, writeTarget) },
                enabled = state.binLoaded && changed && group.validScalar,
                alwaysWrite = activePair != null,
                reason = refusalReason,
                modifier = Modifier.testTag("$testTagPrefix-write-band"),
                options = {
                    WriteStatusLine(group.writeOutcome.toWriteStatus(), Modifier.testTag("$testTagPrefix-status"))
                },
            )
        },
    ) {
        TqViewPills(
            views = LimitMapsGroup.entries,
            selected = state.selectedLimitGroup,
            onSelect = vm::selectLimitGroup,
            label = { it.label },
            optionTag = { "me7-maps-tab-${it.tagSuffix}" },
        )

        Spacer(Modifier.height(8.dp))

        TqViewPills(
            views = group.specs,
            selected = group.selectedSpec,
            onSelect = { vm.selectSpec(isFuelingGroup, it) },
            label = { spec ->
                if (group.resolvedBySpec[spec] != null) spec.displayTitle else "${spec.displayTitle} (N/A)"
            },
            optionTag = { "me7-spec-${it.key.lowercase()}" },
        )

        Spacer(Modifier.height(12.dp))

        Plate(modifier = Modifier.fillMaxWidth()) {
            if (activePair == null || editedMap == null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${group.selectedSpec.key} is not in this definition",
                        style = TqTheme.typography.bodyMedium,
                        color = colors.text2,
                    )
                    TqOutlineButton(
                        text = "Open Setup",
                        onClick = { nav?.openCarSection(CarSection.Setup) },
                        size = TqButtonSize.MEDIUM,
                        modifier = Modifier.testTag("$testTagPrefix-open-setup"),
                    )
                }
            } else {
                val (def, origMap) = activePair
                val zUnit = def.zAxis.unit.ifBlank { "raw" }
                val encRange = group.encodableRange

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = group.selectedSpec.displayTitle,
                            style = TqTheme.typography.titleMedium,
                            color = colors.text,
                        )
                        Text(
                            text = buildString {
                                append("XDF table: ${def.tableName}  |  Unit: $zUnit")
                                if (encRange != null) {
                                    append(
                                        String.format(
                                            Locale.ROOT,
                                            "  |  Encodable range: %.2f .. %.2f",
                                            encRange.start,
                                            encRange.endInclusive,
                                        )
                                    )
                                }
                            },
                            style = TqTheme.typography.monoNumbers,
                            color = colors.text3,
                        )
                    }
                    TqOutlineButton(
                        text = "Reset to BIN",
                        onClick = { vm.resetToBin(isFuelingGroup) },
                        size = TqButtonSize.MEDIUM,
                        modifier = Modifier.testTag("$testTagPrefix-reset"),
                    )
                }

                Spacer(Modifier.height(14.dp))

                if (group.isScalar) {
                    val origVal = origMap.zAxis.firstOrNull()?.firstOrNull() ?: 0.0
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = String.format(Locale.ROOT, "Current BIN: %.3f %s", origVal, zUnit),
                            style = TqTheme.typography.monoNumbers,
                            color = colors.text2,
                        )
                        TqPillField(
                            value = group.scalarText,
                            onValueChange = { vm.updateScalarText(isFuelingGroup, it) },
                            placeholder = "Target ($zUnit)",
                            modifier = Modifier.width(200.dp).testTag("$testTagPrefix-scalar-input"),
                        )
                    }
                } else {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        TqPillField(
                            value = group.scaleFactorText,
                            onValueChange = { vm.updateScaleFactorText(isFuelingGroup, it) },
                            placeholder = "Scale ×",
                            modifier = Modifier.width(120.dp).testTag("$testTagPrefix-scale-input"),
                        )
                        TqOutlineButton(
                            text = "Scale Table",
                            onClick = { vm.applyScaleTable(isFuelingGroup) },
                            size = TqButtonSize.MEDIUM,
                            modifier = Modifier.testTag("$testTagPrefix-scale-apply"),
                        )
                        Spacer(Modifier.width(8.dp))
                        TqPillField(
                            value = group.capValueText,
                            onValueChange = { vm.updateCapValueText(isFuelingGroup, it) },
                            placeholder = "Set All ($zUnit)",
                            modifier = Modifier.width(140.dp).testTag("$testTagPrefix-cap-input"),
                        )
                        TqOutlineButton(
                            text = "Fill Table",
                            onClick = { vm.applyFillTable(isFuelingGroup) },
                            size = TqButtonSize.MEDIUM,
                            modifier = Modifier.testTag("$testTagPrefix-cap-apply"),
                        )
                    }

                    Spacer(Modifier.height(14.dp))

                    MapTable(
                        map = editedMap,
                        editable = true,
                        onMapChanged = { vm.updateEditedMap(isFuelingGroup, it) },
                        testTagPrefix = "$testTagPrefix-table",
                        ringed = ::differs,
                    )
                }
            }
        }
    }

    state.pendingWrite?.let { pending ->
        Me7ProtectionWriteDialog(pending = pending, onConfirm = { vm.confirmWrite() }, onDismiss = { vm.dismissWrite() })
    }
}
