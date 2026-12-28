package ui.screens.drivetrain

import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import di.rememberSpeedLimitViewModel
import domain.model.drivetrain.SpeedLimit
import ui.components.WriteBandValue
import ui.screens.enginespeed.NotFound
import ui.screens.enginespeed.NumberRow
import ui.screens.enginespeed.PlatePair
import ui.screens.enginespeed.SettingsPageScaffold
import ui.screens.enginespeed.SettingsPlate
import ui.screens.enginespeed.SettingsRow
import ui.theme.TqTheme
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

/** Road-speed limiter (`VMAXNB`). Off writes the highest encodable count; only that count reads Off. */
@Composable
fun SpeedLimitScreen() {
    val viewModel = rememberSpeedLimitViewModel()
    val state by viewModel.state.collectAsState()
    val view = state.view
    val edits = state.edits
    SettingsPageScaffold(
        state = state,
        names = if (view != null && SpeedLimit.VMAXNB in view.present) listOf(SpeedLimit.VMAXNB) else emptyList(),
        tag = "speed-limit-page",
        onWrite = { viewModel.write(state.target) },
        values = view?.let(::bandValues).orEmpty(),
    ) {
        if (view == null) return@SettingsPageScaffold
        val plan = view.plan
        if (SpeedLimit.VMAXNB in view.present) {
            PlatePair(
                first = { modifier ->
                    SettingsPlate("Speed limit", modifier) {
                        SettingsRow("Speed limiter", if (plan.on) "On" else "Off") {
                            Switch(
                                checked = plan.on,
                                onCheckedChange = viewModel::enabled,
                                colors = SwitchDefaults.colors(
                                    checkedTrackColor = TqTheme.colors.violet,
                                    uncheckedTrackColor = TqTheme.colors.plate2,
                                ),
                                modifier = Modifier.testTag("speed-limiter-switch"),
                            )
                        }
                        if (plan.on) {
                            NumberRow(
                                label = "Limit",
                                unit = "km/h",
                                value = plan.speedKmh,
                                typed = edits.speedKmh != null && edits.speedKmh != plan.file.speedKmh,
                                tag = "speed-limit-field",
                                onTyped = viewModel::speed,
                            )
                        }
                    }
                },
                second = null,
            )
        }
        NotFound(state.missing)
    }
}

private fun kmh(value: Double?): String? =
    value?.takeIf { it.isFinite() }?.let { NumberFormat.getIntegerInstance(Locale.US).format(it.roundToInt()) }

private fun bandValues(view: SpeedLimitView): List<WriteBandValue> {
    val plan = view.plan
    if (!plan.file.present) return emptyList()
    val before = if (plan.file.on) kmh(plan.file.speedKmh) else "Off"
    val after = if (plan.on) kmh(plan.speedKmh) ?: return emptyList() else "Off"
    return listOf(
        WriteBandValue(
            label = "Speed limit",
            before = before.takeIf { it != after },
            after = after,
            unit = if (plan.on) "km/h" else "",
        ),
    )
}
