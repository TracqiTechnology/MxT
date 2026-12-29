package ui.screens.maf

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import domain.port.ClosedLoopFilterSettings
import domain.port.OpenLoopFilterSettings
import ui.components.ParameterField
import ui.components.parseDecimalOrNull
import ui.theme.TqTheme

@Composable
internal fun ClosedLoopFilterDialog(
    initialSettings: ClosedLoopFilterSettings,
    detectedMlofs: Double = 0.0,
    onDismiss: () -> Unit,
    onApply: (ClosedLoopFilterSettings) -> Unit,
) {
    var minTps by remember(initialSettings) { mutableStateOf(initialSettings.minThrottleAngle.toString()) }
    var minRpm by remember(initialSettings) { mutableStateOf(initialSettings.minRpm.toString()) }
    var maxDt by remember(initialSettings) { mutableStateOf(initialSettings.maxDerivative.toString()) }
    var mlofsText by remember(initialSettings) { mutableStateOf(initialSettings.mlofsKgH.toString()) }
    var robustEstimator by remember(initialSettings) { mutableStateOf(initialSettings.useRobustEstimator) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Configure Closed Loop Filter") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ParameterField(
                    value = minTps,
                    onValueChange = { minTps = it },
                    label = "Minimum Throttle Angle",
                    tooltip = "Minimum throttle plate opening angle (%) to include a log sample. Filters out idle and light-load data — set to your WOT or part-throttle threshold.",
                    modifier = Modifier.fillMaxWidth().testTag("cl-filter-tps"),
                )
                ParameterField(
                    value = minRpm,
                    onValueChange = { minRpm = it },
                    label = "Minimum RPM",
                    tooltip = "Minimum engine speed (RPM) to include a sample. Excludes cranking, idle, and low-speed data that would skew the MLHFM correction.",
                    modifier = Modifier.fillMaxWidth().testTag("cl-filter-rpm"),
                )
                ParameterField(
                    value = maxDt,
                    onValueChange = { maxDt = it },
                    label = "Max dMAFv/dt",
                    tooltip = "Maximum rate of change of MAF sensor voltage per sample interval. Filters out transient spikes during rapid throttle movements that produce unreliable AFR readings.",
                    modifier = Modifier.fillMaxWidth().testTag("cl-filter-maxdt"),
                )
                ParameterField(
                    value = mlofsText,
                    onValueChange = { mlofsText = it },
                    label = "MLOFS Offset (kg/h)",
                    tooltip = "HFM5 zero-flow offset (typically 200 kg/h). Keep 0 when your XDF formula already subtracts 200 (0.1*X - 200); set 200 for raw 0.1*X XDFs so scaling only affects net forward airflow.",
                    modifier = Modifier.fillMaxWidth().testTag("cl-filter-mlofs"),
                )
                if (detectedMlofs > 0.0 && (mlofsText.parseDecimalOrNull() ?: 0.0) == 0.0) {
                    Text(
                        "Detected ~200 kg/h MLOFS floor in MLHFM — consider setting MLOFS Offset to 200.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = robustEstimator,
                        onCheckedChange = { robustEstimator = it },
                        modifier = Modifier.testTag("cl-filter-robust"),
                    )
                    Text(
                        "Use robust median + linear gap fill",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val tps = minTps.parseDecimalOrNull()?.takeIf { it in 0.0..100.0 } ?: return@TextButton
                    val rpm = minRpm.parseDecimalOrNull()?.takeIf { it >= 0.0 } ?: return@TextButton
                    val dt = maxDt.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@TextButton
                    val mlofs = mlofsText.parseDecimalOrNull()?.takeIf { it >= 0.0 } ?: return@TextButton
                    onApply(
                        ClosedLoopFilterSettings(
                            minThrottleAngle = tps,
                            minRpm = rpm,
                            maxDerivative = dt,
                            mlofsKgH = mlofs,
                            useRobustEstimator = robustEstimator,
                        ),
                    )
                },
                modifier = Modifier.testTag("cl-filter-apply"),
            ) { Text("OK") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
internal fun OpenLoopFilterDialog(
    initial: OpenLoopFilterSettings,
    onDismiss: () -> Unit,
    onApply: (OpenLoopFilterSettings) -> String?,
) {
    var minTps by remember(initial) { mutableStateOf(initial.minThrottleAngle.toString()) }
    var minRpm by remember(initial) { mutableStateOf(initial.minRpm.toString()) }
    var minMe7Pts by remember(initial) { mutableStateOf(initial.minMe7Points.toString()) }
    var minAfrPts by remember(initial) { mutableStateOf(initial.minAfrPoints.toString()) }
    var maxAfr by remember(initial) { mutableStateOf(initial.maxAfr.toString()) }
    var fuelInjSize by remember(initial) { mutableStateOf(initial.fuelInjectorSize.toString()) }
    var fuelDensity by remember(initial) { mutableStateOf(initial.gasolineGramsPerCubicCentimeter.toString()) }
    var numInjectors by remember(initial) { mutableStateOf(initial.numFuelInjectors.toString()) }
    var stoichAfrText by remember(initial) { mutableStateOf(initial.stoichAfr.toString()) }
    var transportLagText by remember(initial) { mutableStateOf(initial.transportLagMs.toString()) }
    var mlofsText by remember(initial) { mutableStateOf(initial.mlofsKgH.toString()) }
    var tvubText by remember(initial) { mutableStateOf(initial.tvubDeadTimeMs.toString()) }
    var widebandMe75 by remember(initial) { mutableStateOf(initial.widebandMe75Mode) }
    var cleanBinning by remember(initial) { mutableStateOf(initial.cleanBinning) }
    var saveError by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Configure Open Loop Filter") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
            ) {
                ParameterField(
                    value = minTps, onValueChange = { minTps = it },
                    label = "Minimum Throttle Angle",
                    tooltip = "Minimum throttle plate opening angle (%) to include a sample. Use your WOT threshold (e.g. 80%) to isolate full-load data.",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-tps"),
                )
                ParameterField(
                    value = minRpm, onValueChange = { minRpm = it },
                    label = "Minimum RPM",
                    tooltip = "Minimum engine speed (RPM) to include a sample. Excludes idle and low-speed data that would skew the MLHFM correction.",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-rpm"),
                )
                ParameterField(
                    value = minMe7Pts, onValueChange = { minMe7Pts = it },
                    label = "Minimum ME7 Points",
                    tooltip = "Minimum number of ME7 log samples required per MLHFM voltage bin before a correction is computed. Increase to reduce noise from sparse bins.",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-me7pts"),
                )
                ParameterField(
                    value = minAfrPts, onValueChange = { minAfrPts = it },
                    label = "Minimum AFR Points",
                    tooltip = "Minimum number of wideband AFR samples required per bin. Bins with fewer points are excluded to avoid corrections based on sparse data.",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-afrpts"),
                )
                ParameterField(
                    value = maxAfr, onValueChange = { maxAfr = it },
                    label = "Maximum AFR",
                    tooltip = "AFR readings above this value are excluded as lean spikes or wideband errors. Typical WOT target is 11–13 AFR so values above ~15 are usually invalid.",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-maxafr"),
                )
                ParameterField(
                    value = fuelInjSize, onValueChange = { fuelInjSize = it },
                    label = "Fuel Injector Size (cc/m)",
                    tooltip = "Static injector flow rate (cc/min) at rated pressure. Used together with fuel density to convert injector pulse width into a fuel mass estimate.",
                    modifier = Modifier.fillMaxWidth(),
                )
                ParameterField(
                    value = fuelDensity, onValueChange = { fuelDensity = it },
                    label = "Fuel Density (g/cc)",
                    tooltip = "Mass of fuel per cc (g/cc). Pump gasoline ≈ 0.745 g/cc. Used to convert volumetric injector flow into mass flow for the MLHFM correction.",
                    modifier = Modifier.fillMaxWidth(),
                )
                ParameterField(
                    value = numInjectors, onValueChange = { numInjectors = it },
                    label = "Fuel Injectors",
                    tooltip = "Number of fuel injectors. Typically 4 for inline-4, 5 for inline-5, or 6 for V6 (e.g. S4/RS4 2.7T).",
                    modifier = Modifier.fillMaxWidth(),
                )
                ParameterField(
                    value = stoichAfrText, onValueChange = { stoichAfrText = it },
                    label = "Stoich AFR (14.7 Gas / 9.77 E85)",
                    tooltip = "Stoichiometric AFR used to convert external wideband AFR to lambda (14.7 for gasoline, 9.765 for E85).",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-stoich"),
                )
                ParameterField(
                    value = transportLagText, onValueChange = { transportLagText = it },
                    label = "Wideband Transport Lag (ms)",
                    tooltip = "Exhaust transport delay between cylinder combustion and wideband sensor reading (0 = off, typically 150–250 ms).",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-lag"),
                )
                ParameterField(
                    value = mlofsText, onValueChange = { mlofsText = it },
                    label = "MLOFS Offset (kg/h)",
                    tooltip = "HFM5 zero-flow offset (0 when XDF already subtracts 200; 200 for raw 0.1*X XDFs).",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-mlofs"),
                )
                ParameterField(
                    value = tvubText, onValueChange = { tvubText = it },
                    label = "Injector Dead Time TVUB (ms)",
                    tooltip = "Dead time subtracted from logged injector pulse width ti_b1 when estimating fuel-based airflow.",
                    modifier = Modifier.fillMaxWidth().testTag("ol-filter-tvub"),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = widebandMe75,
                        onCheckedChange = { widebandMe75 = it },
                        modifier = Modifier.testTag("ol-filter-wideband-me75"),
                    )
                    Text("Wideband ME7.5 mode (allow B_lr=1 WOT with lamsoni_w)", style = MaterialTheme.typography.bodySmall)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = cleanBinning,
                        onCheckedChange = { cleanBinning = it },
                        modifier = Modifier.testTag("ol-filter-clean-binning"),
                    )
                    Text("Nearest-bin median estimator (no double-binning)", style = MaterialTheme.typography.bodySmall)
                }
            }
            // Below what scrolls, so it is seen wherever the dialog is.
            saveError?.let {
                Text(
                    it,
                    style = TqTheme.typography.bodySmall,
                    color = TqTheme.colors.bad,
                    modifier = Modifier.testTag("ol-filter-save-error"),
                )
            }
            }
        },
        confirmButton = {
            TextButton(modifier = Modifier.testTag("ol-filter-apply"), onClick = {
                val tps = minTps.parseDecimalOrNull()?.takeIf { it in 0.0..100.0 } ?: return@TextButton
                val rpm = minRpm.parseDecimalOrNull()?.takeIf { it >= 0.0 } ?: return@TextButton
                val me7Pts = minMe7Pts.toIntOrNull()?.takeIf { it > 0 } ?: return@TextButton
                val afrPts = minAfrPts.toIntOrNull()?.takeIf { it > 0 } ?: return@TextButton
                val afrMax = maxAfr.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@TextButton
                val injSize = fuelInjSize.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@TextButton
                val density = fuelDensity.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@TextButton
                val nInj = numInjectors.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@TextButton
                val stoich = stoichAfrText.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@TextButton
                val lag = transportLagText.parseDecimalOrNull()?.takeIf { it >= 0.0 } ?: return@TextButton
                val mlofs = mlofsText.parseDecimalOrNull()?.takeIf { it >= 0.0 } ?: return@TextButton
                val tvub = tvubText.parseDecimalOrNull()?.takeIf { it >= 0.0 } ?: return@TextButton
                saveError = onApply(
                    OpenLoopFilterSettings(
                        minThrottleAngle = tps,
                        minRpm = rpm,
                        minMe7Points = me7Pts,
                        minAfrPoints = afrPts,
                        maxAfr = afrMax,
                        fuelInjectorSize = injSize,
                        gasolineGramsPerCubicCentimeter = density,
                        numFuelInjectors = nInj,
                        stoichAfr = stoich,
                        transportLagMs = lag,
                        mlofsKgH = mlofs,
                        widebandMe75Mode = widebandMe75,
                        cleanBinning = cleanBinning,
                        tvubDeadTimeMs = tvub,
                    ),
                )
            }) { Text("OK") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
