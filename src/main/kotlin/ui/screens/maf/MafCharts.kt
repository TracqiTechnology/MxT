package ui.screens.maf

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import domain.model.closedloopfueling.ClosedLoopFuelingCorrection
import domain.model.openloopfueling.correction.OpenLoopMlhfmCorrection
import org.apache.commons.math3.stat.descriptive.moment.Mean
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.ScatterPlot
import ui.theme.TqTheme
import ui.theme.chartGreen
import ui.theme.chartRed

@Composable
internal fun AfrCorrectionChart(correction: ClosedLoopFuelingCorrection) {
    val tq = TqTheme.colors
    val mean = remember { Mean() }

    val rawPoints = remember(correction) {
        correction.correctionsAfrMap.flatMap { (voltage, values) ->
            values.map { voltage to it }
        }
    }
    val meanLine = remember(correction) {
        correction.meanAfrMap.mapNotNull { (voltage, value) ->
            if (value.isNaN()) null else voltage to value
        }
    }
    val modeLine = remember(correction) {
        correction.modeAfrMap.mapNotNull { (voltage, modes) ->
            if (modes.isEmpty()) null
            else {
                val value = mean.evaluate(modes, 0, modes.size)
                if (value.isNaN()) null else voltage to value
            }
        }
    }
    val correctedLine = remember(correction) {
        correction.correctedAfrMap.map { (voltage, value) -> voltage to value }
    }

    val series = listOf(
        ChartSeries("AFR Corrections %", rawPoints, tq.violet, showLine = false, showPoints = true),
        ChartSeries("Final AFR Correction %", correctedLine, tq.chartRed, showLine = true, showPoints = false),
        ChartSeries("Mean AFR Correction %", meanLine, tq.chartGreen, showLine = true, showPoints = false),
        ChartSeries("Mode AFR Correction %", modeLine, tq.chart[6], showLine = true, showPoints = false),
    )

    ScatterPlot(
        series = series,
        title = "AFR Correction %",
        xAxisLabel = "Voltage",
        yAxisLabel = "Correction %",
    )
}

@Composable
internal fun DerivativeChart(correction: ClosedLoopFuelingCorrection) {
    val tq = TqTheme.colors
    val points = remember(correction) {
        correction.filteredVoltageDt.flatMap { (voltage, values) ->
            values.map { voltage to it }
        }
    }
    val series = listOf(
        ChartSeries("dMAFv/dt", points, tq.violet, showLine = false, showPoints = true),
    )

    ScatterPlot(
        series = series,
        title = "Derivative",
        xAxisLabel = "Voltage",
        yAxisLabel = "dMAFv/dt",
    )
}

@Composable
internal fun OpenLoopAfrCorrectionChart(correction: OpenLoopMlhfmCorrection) {
    val tq = TqTheme.colors
    val mean = remember { Mean() }

    val rawPoints = remember(correction) {
        correction.correctionsAfrMap.flatMap { (voltage, values) ->
            values.filter { !it.isNaN() }.map { voltage to it }
        }
    }
    val meanLine = remember(correction) {
        correction.meanAfrMap.filter { !it.value.isNaN() }.map { (voltage, value) -> voltage to value }
    }
    val modeLine = remember(correction) {
        correction.modeAfrMap.mapNotNull { (voltage, modes) ->
            if (modes.isEmpty()) null
            else voltage to mean.evaluate(modes, 0, modes.size)
        }
    }
    val correctedLine = remember(correction) {
        correction.correctedAfrMap.filter { !it.value.isNaN() }.map { (voltage, value) -> voltage to value }
    }

    val series = listOf(
        ChartSeries("AFR Corrections %", rawPoints, tq.violet, showLine = false, showPoints = true),
        ChartSeries("Final AFR Correction %", correctedLine, tq.chartRed, showLine = true, showPoints = false),
        ChartSeries("Mean AFR Correction %", meanLine, tq.chartGreen, showLine = true, showPoints = false),
        ChartSeries("Mode AFR Correction %", modeLine, tq.chart[6], showLine = true, showPoints = false),
    )

    ScatterPlot(
        series = series,
        title = "AFR Correction %",
        xAxisLabel = "Voltage",
        yAxisLabel = "Correction %",
    )
}

@Composable
internal fun FuelingChart(fuelingPlot: MafFuelingPlot) {
    val tq = TqTheme.colors
    val series = remember(fuelingPlot, tq) {
        buildList {
            for ((_, points) in fuelingPlot.desiredAfrSeries) {
                add(ChartSeries("Desired AFR", points, tq.violet, showLine = true, showPoints = false))
            }
            for ((_, points) in fuelingPlot.actualAfrSeries) {
                add(ChartSeries("Actual AFR", points, tq.chartRed, showLine = true, showPoints = false))
            }
        }
    }

    LineChart(
        series = series,
        title = "Fueling",
        xAxisLabel = "RPM",
        yAxisLabel = "AFR",
    )
}

@Composable
internal fun AirflowChart(airflowPlot: MafAirflowPlot) {
    val tq = TqTheme.colors
    val series = remember(airflowPlot, tq) {
        buildList {
            for ((_, points) in airflowPlot.measuredSeries) {
                add(ChartSeries("Measured airflow", points, tq.violet, showLine = true, showPoints = false))
            }
            for ((_, points) in airflowPlot.estimatedSeries) {
                add(ChartSeries("Estimated airflow", points, tq.chartRed, showLine = true, showPoints = false))
            }
        }
    }

    LineChart(
        series = series,
        title = "Airflow",
        xAxisLabel = "RPM",
        yAxisLabel = "g/sec",
    )
}
