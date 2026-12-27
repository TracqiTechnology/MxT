package ui.screens.enginespeed

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import di.rememberRevLimitViewModel
import domain.math.map.Map3d
import domain.model.me7settings.CutBy
import domain.model.me7settings.RevLimitState
import ui.components.MapTable
import ui.components.WriteBandValue
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqSegmented
import ui.theme.TqTheme
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

private val names = listOf("NMAX", "NMAXOG", "DNMAXH", "NMAXF")

/** Rev limit, launch control and the ignition cut. State comes from the file; the band writes what differs. */
@Composable
fun RevLimitScreen() {
    val viewModel = rememberRevLimitViewModel()
    val state by viewModel.state.collectAsState()
    val view = state.view
    val edits = state.edits
    SettingsPageScaffold(
        state = state,
        names = view?.let { shown -> names.filter { it in shown.present } }.orEmpty(),
        tag = "rev-limit-page",
        onWrite = { viewModel.write(state.target) },
        values = view?.let(::bandValues).orEmpty(),
        warning = { if (view?.plan?.turnsIgnitionOn == true) FuelWarning() },
    ) {
        if (view == null) return@SettingsPageScaffold
        val plan = view.plan
        PlatePair(
            first = { modifier ->
                SettingsPlate("Rev limit", modifier) {
                    if ("NMAX" in view.present) {
                        NumberRow(
                            "Rev limit", "rpm", plan.rev, edits.rev != null && edits.rev != plan.file.rev,
                            "rev-limit-field", viewModel::rev,
                        )
                    }
                    if (view.canCutByIgnition) {
                        SettingsRow("Cut by") {
                            TqSegmented(
                                options = CutBy.entries,
                                selected = plan.cutBy,
                                onSelect = viewModel::cutBy,
                                label = { if (it == CutBy.TORQUE) "Torque" else "Ignition" },
                                optionTag = { "cut-by-${it.name}" },
                            )
                        }
                    }
                    if ("DNMAXH" in view.present) {
                        NumberRow(
                            "Fuel cut above the limit", "rpm", view.fuelCutAbove, edits.fuelCutAbove != null,
                            "fuel-cut-field", viewModel::fuelCutAbove,
                        )
                    }
                    if ("NMAXF" in view.present) {
                        NumberRow(
                            "Overspeed fault at", "rpm", view.overspeed, edits.overspeed != null,
                            "overspeed-field", viewModel::overspeed,
                        )
                    }
                }
            },
            second = if ("NMAXOG" in view.present && "NMAX" in view.present) { modifier ->
                SettingsPlate("Launch control", modifier) {
                    SettingsRow("Launch control", if (plan.launchOn) "On" else "Off") {
                        Switch(
                            checked = plan.launchOn,
                            onCheckedChange = viewModel::launch,
                            colors = SwitchDefaults.colors(
                                checkedTrackColor = TqTheme.colors.violet,
                                uncheckedTrackColor = TqTheme.colors.plate2,
                            ),
                            modifier = Modifier.testTag("launch-switch"),
                        )
                    }
                    if (plan.launchOn) {
                        NumberRow(
                            "Launch at", "rpm", plan.launchAt,
                            edits.launchAt != null && edits.launchAt != plan.file.launchAt,
                            "launch-at-field", viewModel::launchAt,
                        )
                        if ("VNMX" in view.present) {
                            NumberRow(
                                "Released above", "km/h", view.releasedAbove, edits.releasedAbove != null,
                                "released-above-field", viewModel::releasedAbove,
                            )
                        }
                        view.timerSeconds?.let { seconds ->
                            SettingsRow("Longest stretch above launch rpm", "min") {
                                Text(
                                    minutes(seconds),
                                    style = TqTheme.typography.monoNumbers,
                                    color = TqTheme.colors.text,
                                    modifier = Modifier.testTag("launch-stretch"),
                                )
                            }
                        }
                    }
                }
            } else null,
        )
        NotFound(state.missing)
        view.notes.forEach {
            Text(it, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2)
        }
        val dwell = plan.dwell
        // A zero row stays on the page whatever Cut by says, so that it can be typed back.
        val zeroRow = view.fileDwell?.let(RevLimitState::endsInZero) == true
        if (dwell != null && (plan.cutBy == CutBy.IGNITION || plan.file.cutBy == CutBy.IGNITION || zeroRow)) {
            DwellPlate(dwell, view.fileDwell, edits.dwell.size, viewModel)
        }
    }
}

@Composable
private fun DwellPlate(dwell: Map3d, file: Map3d?, typed: Int, viewModel: RevLimitViewModel) {
    Plate(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Kicker("KFTSRL · dwell ms", Modifier.weight(1f))
            if (typed > 0) {
                Text("$typed by hand", style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2)
                TqOutlineButton("Reset", onClick = viewModel::resetDwell, small = true, modifier = Modifier.testTag("dwell-reset"))
            }
        }
        MapTable(
            map = dwell,
            testTagPrefix = "dwell",
            decimals = 1,
            ringed = { row, column ->
                file != null && (dwell.zAxis[row][column] != file.zAxis[row][column] || dwell.yAxis[row] != file.yAxis[row])
            },
            onCellsCommitted = { cells -> viewModel.dwell(cells.associate { (it.row to it.column) to it.value }) },
        )
    }
}

@Composable
private fun FuelWarning() {
    Row(
        modifier = Modifier.testTag("ignition-warning"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        StatusDot(StatusKind.Warn)
        Text("Unburnt fuel reaches the exhaust", style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2)
    }
}

private fun minutes(seconds: Double): String {
    val whole = seconds.roundToInt()
    return "%d:%02d".format(Locale.ROOT, whole / 60, whole % 60)
}

private fun rpm(value: Double?): String? =
    value?.takeIf { it.isFinite() }?.let { NumberFormat.getIntegerInstance(Locale.US).format(it.roundToInt()) }

private fun bandValues(view: RevLimitView): List<WriteBandValue> {
    val plan = view.plan
    fun launch(on: Boolean, at: Double?) = if (on) rpm(at) ?: "Off" else "Off"
    val before = rpm(plan.file.rev)
    val after = rpm(plan.rev) ?: return emptyList()
    val launchBefore = launch(plan.file.launch, plan.file.launchAt)
    val launchAfter = launch(plan.launchOn && "NMAXOG" in view.present, plan.launchAt)
    return listOfNotNull(
        WriteBandValue("Rev limit", before.takeIf { it != after }, after, "rpm"),
        WriteBandValue(
            "Launch", launchBefore.takeIf { it != launchAfter }, launchAfter,
            if (launchAfter == "Off") "" else "rpm",
        ).takeIf { "NMAXOG" in view.present },
    )
}
