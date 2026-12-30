package ui.screens.drivetrain

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import di.rememberTractionViewModel
import domain.math.map.Map3d
import domain.model.drivetrain.AsrMode
import domain.model.drivetrain.Traction
import ui.components.MapTable
import ui.components.WriteBandValue
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqSegmented
import ui.components.tq.TqSwitch
import ui.screens.enginespeed.NotFound
import ui.screens.enginespeed.NumberRow
import ui.screens.enginespeed.PlatePair
import ui.screens.enginespeed.SettingsPageScaffold
import ui.screens.enginespeed.SettingsPlate
import ui.screens.enginespeed.SettingsRow
import ui.theme.MxtDimens
import ui.theme.TqTheme
import kotlin.math.abs

/**
 * Traction control (`CWMSRCAN`, `KLDMASRL`, `NASNOTKL`) and left-foot braking (`NWPMBBR`, `VWPMBBR`).
 * The write band warns about lost automatic shift torque reduction before writing ASR Off.
 * An open Off file keeps its warning and can restore the stall guard from history or manual values.
 */
@Composable
fun TractionScreen() {
    val viewModel = rememberTractionViewModel()
    val state by viewModel.state.collectAsState()
    val view = state.view
    val edits = state.edits
    val restNames = buildList {
        if (view != null && Traction.CWMSRCAN in view.present) add(Traction.CWMSRCAN)
        else if (view != null) {
            if (Traction.NWPMBBR in view.present) add(Traction.NWPMBBR)
            if (Traction.VWPMBBR in view.present) add(Traction.VWPMBBR)
        }
    }
    SettingsPageScaffold(
        state = state,
        names = restNames,
        tag = "traction-page",
        onWrite = { viewModel.write(state.target) },
        values = view?.let(::bandValues).orEmpty(),
        warning = {
            if (view != null && view.plan.asr == AsrMode.OFF && view.plan.file.asr != AsrMode.OFF) {
                GearboxWarning("Automatic gearbox loses shift torque reduction")
            }
        },
    ) {
        if (view == null) return@SettingsPageScaffold
        val plan = view.plan
        val hasTraction = Traction.CWMSRCAN in view.present
        val hasBraking = Traction.NWPMBBR in view.present || Traction.VWPMBBR in view.present

        PlatePair(
            first = { modifier ->
                SettingsPlate("Traction", modifier) {
                    if (hasTraction) {
                        SettingsRow("Traction control (ASR)") {
                            TqSegmented(
                                options = Traction.offeredAsr(plan.file.asr, view.present),
                                selected = plan.asr,
                                onSelect = { if (it != plan.asr) viewModel.asr(it) },
                                label = { mode ->
                                    when (mode) {
                                        AsrMode.ON -> "On"
                                        AsrMode.IGNITION_ONLY -> "Ignition only"
                                        AsrMode.OFF -> "Off"
                                    }
                                },
                                optionTag = { "asr-${it.name}" },
                            )
                        }
                        SettingsRow("Engine drag control (MSR)", if (plan.msrOn) "On" else "Off") {
                            TqSwitch(
                                checked = plan.msrOn,
                                onCheckedChange = viewModel::msr,
                                modifier = Modifier.testTag("msr-switch"),
                                changed = plan.msrOn != plan.file.msrOn,
                            )
                        }
                    } else {
                        if (plan.file.asr == AsrMode.OFF) {
                            SettingsRow("Traction control (ASR)") {
                                Text("Off", style = TqTheme.typography.labelMedium, color = TqTheme.colors.text)
                            }
                        }
                        Text(
                            "CWMSRCAN is not in this definition",
                            style = TqTheme.typography.bodySmall,
                            color = TqTheme.colors.text2,
                        )
                    }
                }
            },
            second = if (hasBraking) { modifier ->
                SettingsPlate("Brake and throttle", modifier) {
                    SettingsRow("Left-foot braking", if (plan.leftFootBraking) "On" else "Off") {
                        TqSwitch(
                            checked = plan.leftFootBraking,
                            onCheckedChange = viewModel::leftFootBraking,
                            modifier = Modifier.testTag("lfb-switch"),
                            changed = plan.leftFootBraking != plan.file.leftFootBraking,
                        )
                    }
                    if (plan.needsManualNwpmbbr) {
                        NumberRow(
                            label = "NWPMBBR",
                            unit = "rpm",
                            value = edits.nwpmbbr,
                            typed = edits.nwpmbbr != null,
                            tag = "nwpmbbr-field",
                            onTyped = viewModel::nwpmbbr,
                        )
                    }
                    if (plan.needsManualVwpmbbr) {
                        NumberRow(
                            label = "VWPMBBR",
                            unit = "km/h",
                            value = edits.vwpmbbr,
                            typed = edits.vwpmbbr != null,
                            tag = "vwpmbbr-field",
                            onTyped = viewModel::vwpmbbr,
                        )
                    }
                }
            } else null,
        )

        if (plan.file.asr == AsrMode.OFF) {
            GearboxWarning(
                "ASR Off also stops the gearbox asking for less torque on a shift",
                Modifier.testTag("asr-off-warning"),
            )
        }

        val kldMap = plan.kldmasrl
        if (plan.needsManualKldmasrl && kldMap != null) {
            ManualCurvePlate(
                title = "KLDMASRL · % over rpm",
                map = kldMap,
                fileMap = view.fileKldmasrl,
                prefix = "kldmasrl",
                decimals = 1,
                typedColumns = edits.kldmasrl.keys,
                onCells = viewModel::kldmasrl,
                onReset = viewModel::resetKldmasrl,
            )
        }

        val nasMap = plan.nasnotkl
        if (plan.needsManualNasnotkl && nasMap != null) {
            ManualCurvePlate(
                title = "NASNOTKL · rpm over °C",
                map = nasMap,
                fileMap = view.fileNasnotkl,
                prefix = "nasnotkl",
                decimals = 0,
                typedColumns = edits.nasnotkl.keys,
                onCells = viewModel::nasnotkl,
                onReset = viewModel::resetNasnotkl,
            )
        }

        NotFound(state.missing)
        view.notes.forEach {
            Text(it, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2)
        }
    }
}

@Composable
private fun ManualCurvePlate(
    title: String,
    map: Map3d,
    fileMap: Map3d?,
    prefix: String,
    decimals: Int,
    typedColumns: Set<Int>,
    onCells: (Map<Int, Double>) -> Unit,
    onReset: () -> Unit,
) {
    val cells = Traction.curveCells(map)
    val fileCells = fileMap?.let(Traction::curveCells)
    val horizontal = Map3d(
        xAxis = if (map.xAxis.size == cells.size) map.xAxis else map.yAxis,
        yAxis = arrayOf(0.0),
        zAxis = arrayOf(cells.toTypedArray()),
    )
    Plate(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Kicker(title, Modifier.weight(1f))
            if (typedColumns.isNotEmpty()) {
                Text("${typedColumns.size} by hand", style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2)
                TqOutlineButton("Reset", onClick = onReset, small = true, modifier = Modifier.testTag("$prefix-reset"))
            }
        }
        Spacer(Modifier.height(MxtDimens.space3))
        MapTable(
            map = horizontal,
            testTagPrefix = prefix,
            decimals = decimals,
            rowLabels = listOf(prefix.uppercase()),
            ringed = { _, col ->
                fileCells != null && col < fileCells.size && abs(cells[col] - fileCells[col]) > 1e-6
            },
            typed = { _, col -> col in typedColumns },
            onCellsCommitted = { edited ->
                onCells(edited.associate { it.column to it.value })
            },
        )
    }
}

@Composable
private fun GearboxWarning(message: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MxtDimens.space2),
    ) {
        StatusDot(StatusKind.Warn)
        Text(
            message,
            style = TqTheme.typography.bodySmall,
            color = TqTheme.colors.text2,
        )
    }
}

private fun bandValues(view: TractionView): List<WriteBandValue> {
    val before = view.plan.file.cwmsrcan ?: return emptyList()
    val after = view.plan.proposedCwmsrcan ?: before
    return listOf(
        WriteBandValue(
            label = Traction.CWMSRCAN,
            before = before.toString().takeIf { before != after },
            after = after.toString(),
            unit = "",
        ),
    )
}
