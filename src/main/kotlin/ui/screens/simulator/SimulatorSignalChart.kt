package ui.screens.simulator

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import domain.model.simulator.plant.HeldOutAccuracy
import domain.model.simulator.plant.OutsideLogs
import domain.model.simulator.plant.SimulatedStep
import ui.components.ChartBand
import ui.components.ChartBandPoint
import ui.components.ChartRegion
import ui.components.ChartSeries
import ui.components.LineChart
import ui.theme.TqTheme
import java.util.Locale

internal enum class SimulatorSignal(
    val value: ((SimulatedStep) -> Double)?,
    val error: ((HeldOutAccuracy) -> Double?)?,
    val errorUnit: String,
    val decimals: Int,
    val outside: Set<OutsideLogs>
) {
    BOOST(SimulatedStep::relativeBoostMbar, HeldOutAccuracy::boostErrorMbar, " mbar", 0, engineOutside),
    DUTY(SimulatedStep::wgdcPct, HeldOutAccuracy::wgdcErrorPct, "%", 1, engineOutside),
    LOAD(SimulatedStep::rlTruePct, HeldOutAccuracy::loadErrorPct, "%", 1, engineOutside),
    TRIM(SimulatedStep::predictedStftPct, HeldOutAccuracy::stftErrorPct, "%", 1, setOf(OutsideLogs.FUELING)),
    LAMBDA(SimulatedStep::predictedLambda, HeldOutAccuracy::lambdaError, " λ", 3, setOf(OutsideLogs.FUELING)),
    IGNITION(SimulatedStep::actualTimingDeg, HeldOutAccuracy::ignitionErrorDeg, "°", 1, setOf(OutsideLogs.KNOCK)),
    DYNO(null, null, "", 0, engineOutside)
}

private val engineOutside = setOf(OutsideLogs.TURBO, OutsideLogs.AIRFLOW)

@Composable
internal fun SimulatorSignalChart(
    series: List<ChartSeries>,
    candidate: List<SimulatedStep>,
    signal: SimulatorSignal,
    accuracy: HeldOutAccuracy?,
    yAxisLabel: String
) {
    val tq = TqTheme.colors
    val candidateTrace = series.firstOrNull { it.name.startsWith("Candidate ") && !it.dashed }?.name
    val bands = remember(candidate, signal, accuracy, candidateTrace, tq.warnFill) {
        val error = accuracy?.let { signal.error?.invoke(it) }?.takeIf { it.isFinite() && it >= 0.0 }
        val value = signal.value
        if (error == null || value == null) emptyList() else {
            val formatted = String.format(Locale.ROOT, "%.${signal.decimals}f", error)
            listOf(ChartBand(
                "±$formatted${signal.errorUnit}",
                tq.warnFill,
                candidate.map { step ->
                    value(step).takeIf { it.isFinite() }?.let { ChartBandPoint(step.rpm, it - error, it + error) }
                },
                seriesName = candidateTrace
            ))
        }
    }
    val regions = remember(candidate, signal, tq.violetFill) {
        buildList {
            var start: Double? = null
            for (step in candidate) {
                if (step.outsideLogs.any { it in signal.outside }) {
                    if (start == null) start = step.rpm
                } else {
                    start?.let { add(ChartRegion("Beyond the logs", tq.violetFill, it, step.rpm)) }
                    start = null
                }
            }
            start?.let { add(ChartRegion("Beyond the logs", tq.violetFill, it, candidate.last().rpm)) }
        }
    }
    LineChart(series = series, xAxisLabel = "RPM", yAxisLabel = yAxisLabel, bands = bands, regions = regions)
}
