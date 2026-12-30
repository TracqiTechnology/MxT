package ui.screens.axisrescaler

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import di.rememberAxisRescalerViewModel
import di.rememberTorqueTimingViewModel
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ui.navigation.NavigationState
import ui.screens.configuration.AutoApplyProfile
import ui.screens.torquetiming.TorqueTimingUiState

/** The Axis Rescaler of the open car, with what it takes from Torque & Timing. */
@Composable
fun AxisRescalerPage(navState: NavigationState) {
    // Which maps are the torque maps comes from the car's map choices, applied as on the Calibration pages.
    AutoApplyProfile(navState = navState, onlyWhenRecorded = true)
    val viewModel = rememberAxisRescalerViewModel()
    val state by viewModel.uiState.collectAsState()
    val timingOffered = navState.isStepOffered(CalibrationStepId.TORQUE_TIMING)
    val loadAxis = if (state.hasTorqueTiming) {
        val torque by rememberTorqueTimingViewModel().uiState.collectAsState()
        torqueLoadAxis(torque)
    } else {
        null
    }
    AxisRescalerScreen(
        viewModel = viewModel,
        loadAxis = loadAxis,
        onOpenTorqueTiming = if (timingOffered) ({ navState.openStep(CalibrationStepId.TORQUE_TIMING) }) else null,
    )
}

/**
 * The load axis Torque & Timing shows, with what is typed there: KFMIOP's, and where KFMIOP is a single value the
 * load axis of the ignition maps.
 */
private fun torqueLoadAxis(state: TorqueTimingUiState): List<Double>? = sequenceOf(
    state.kfmiopState.finalOutputKfmiop?.xAxis,
    state.kfmiopState.normalizedKfmiop?.xAxis,
    state.kfzwopState.editedXAxis.firstOrNull(),
    state.kfzwopState.outputKfzwop?.xAxis,
    state.kfzwState.editedXAxis.firstOrNull(),
    state.kfzwState.outputKfzw?.xAxis,
).firstOrNull { it != null && it.isNotEmpty() }?.toList()
