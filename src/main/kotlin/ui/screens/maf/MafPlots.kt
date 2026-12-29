package ui.screens.maf

import data.contract.AfrLogFileContract
import data.contract.Me7LogFileContract
import domain.derivative.Derivative
import domain.math.map.Map3d
import domain.model.airflow.AirflowEstimation
import domain.model.openloopfueling.align.LogAligner
import domain.model.openloopfueling.align.LogAlignment
import domain.model.openloopfueling.align.LogPairKey
import domain.model.openloopfueling.align.OpenLoopLogMatches
import domain.model.openloopfueling.align.OpenLoopMe7Log
import domain.model.openloopfueling.align.OpenLoopPulls
import domain.model.openloopfueling.align.OpenLoopWidebandLog
import domain.port.OpenLoopFilterSettings
import domain.session.mafPullFilter

/** Samples of the derivative filter, as the Logs view draws them. */
data class MafDerivativePlot(
    val excludedPoints: List<Pair<Double, Double>> = emptyList(),
    val includedPoints: List<Pair<Double, Double>> = emptyList(),
)

data class MafFuelingPlot(
    val desiredAfrSeries: List<Pair<String, List<Pair<Double, Double>>>> = emptyList(),
    val actualAfrSeries: List<Pair<String, List<Pair<Double, Double>>>> = emptyList(),
)

data class MafAirflowPlot(
    val measuredSeries: List<Pair<String, List<Pair<Double, Double>>>> = emptyList(),
    val estimatedSeries: List<Pair<String, List<Pair<Double, Double>>>> = emptyList(),
)

/**
 * One ME7 log and one wideband log on the Alignment view. A shift of zero is where the two clocks agree, or where both
 * logs start if the clocks put them apart.
 */
data class MafAlignmentView(
    val key: LogPairKey,
    val offsetSeconds: Double,
    val clockOffsetSeconds: Double,
    val alignment: LogAlignment,
    val me7Rpm: List<Pair<Double, Double>>,
    /** On the ME7 log's time. */
    val widebandRpm: List<Pair<Double, Double>>,
    /** Start and end of each open-loop pull of the ME7 log. */
    val pulls: List<Pair<Double, Double>>,
) {
    val shiftSeconds: Double get() = offsetSeconds - clockOffsetSeconds
}

/** Pure mappers from logs to the MAF page's charts. */
object MafPlots {

    fun derivative(
        logs: Map<Me7LogFileContract.Header, List<Double>>,
        mlhfm: Map3d?,
        maxDerivative: Double,
    ): MafDerivativePlot {
        if (logs.isEmpty() || mlhfm == null) return MafDerivativePlot()
        val dtMap = Derivative.getMlfhm(logs, mlhfm)
        val excluded = mutableListOf<Pair<Double, Double>>()
        val included = mutableListOf<Pair<Double, Double>>()
        for (voltage in mlhfm.yAxis) {
            for (value in dtMap[voltage] ?: continue) {
                if (value > maxDerivative) excluded.add(voltage to value) else included.add(voltage to value)
            }
        }
        return MafDerivativePlot(excluded, included)
    }

    /**
     * Requested and measured AFR of every measured pull. While nothing is measured, the pulls of the ME7 logs (or of
     * the wideband logs, without an ME7 log): AFR from another drive is never drawn against this one's request.
     */
    fun fueling(
        me7Logs: List<OpenLoopMe7Log>,
        widebandLogs: List<OpenLoopWidebandLog>,
        matches: OpenLoopLogMatches,
        settings: OpenLoopFilterSettings,
    ): MafFuelingPlot {
        val filter = settings.mafPullFilter()
        val measured = matches.aligned.flatMap { OpenLoopPulls.measured(it, filter) }
        val me7Pulls = if (measured.isNotEmpty()) measured.map { it.me7 }
        else me7Logs.flatMap { OpenLoopPulls.inMe7Log(it.data, filter) }

        val desired = me7Pulls.mapIndexedNotNull { i, pull ->
            val requested = pull[Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER] ?: return@mapIndexedNotNull null
            val rpm = pull[Me7LogFileContract.Header.RPM_COLUMN_HEADER] ?: return@mapIndexedNotNull null
            "Desired AFR ${i + 1}" to rpm.indices.map { rpm[it] to requested[it] * settings.stoichAfr }
        }
        val actual = when {
            measured.isNotEmpty() -> measured.mapIndexed { i, pull ->
                val rpm = pull.me7[Me7LogFileContract.Header.RPM_COLUMN_HEADER].orEmpty()
                "Actual AFR ${i + 1}" to rpm.indices.mapNotNull { j -> pull.measuredAfr[j]?.let { rpm[j] to it } }
            }
            me7Logs.isEmpty() -> widebandLogs.flatMap { OpenLoopPulls.inWidebandLog(it.data, filter) }.mapIndexed { i, pull ->
                val afr = pull[AfrLogFileContract.AFR_HEADER].orEmpty()
                "Actual AFR ${i + 1}" to pull[AfrLogFileContract.RPM_HEADER].orEmpty().mapIndexed { j, rpm -> rpm to afr[j] }
            }
            else -> emptyList()
        }
        return MafFuelingPlot(desiredAfrSeries = desired, actualAfrSeries = actual)
    }

    fun airflow(estimation: AirflowEstimation?): MafAirflowPlot {
        if (estimation == null) return MafAirflowPlot()
        fun series(name: String, values: List<List<Double>>) = values.indices.map { i ->
            val rpm = estimation.measuredRpmLogs[i]
            "$name ${i + 1}" to rpm.indices.map { j -> rpm[j] to values[i][j] }
        }
        return MafAirflowPlot(
            measuredSeries = series("Measured Airflow", estimation.measuredAirflowGramsPerSecondLogs),
            estimatedSeries = series("Estimated Airflow", estimation.estimatedAirflowGramsPerSecondLogs),
        )
    }

    /** The two engine speeds on the ME7 log's time, at the offset the pair has now. */
    fun alignment(state: MafUiState, key: LogPairKey): MafAlignmentView? {
        val me7 = state.me7Logs.firstOrNull { it.id == key.me7Id } ?: return null
        val wideband = state.widebandLogs.firstOrNull { it.id == key.widebandId } ?: return null
        val match = state.matches.logs.firstOrNull { it.id == key.me7Id }
            ?.widebands?.firstOrNull { it.id == key.widebandId } ?: return null
        // A shift by hand does not move the zero it is counted from.
        val clock = LogAligner.clockOffset(me7.rpm, wideband.rpm, me7.startClock, near = match.automaticOffset)
        val offset = state.manualOffsets[key] ?: match.automaticOffset ?: clock
        return MafAlignmentView(
            key = key,
            offsetSeconds = offset,
            clockOffsetSeconds = clock,
            alignment = match.alignment,
            me7Rpm = List(me7.rpm.size) { me7.rpm.time(it) to me7.rpm.rpm(it) },
            widebandRpm = List(wideband.rpm.size) { wideband.rpm.time(it) - offset to wideband.rpm.rpm(it) },
            pulls = OpenLoopPulls.inMe7Log(me7.data, state.openSettings.mafPullFilter()).mapNotNull { pull ->
                pull[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]?.let { it.first() to it.last() }
            },
        )
    }
}
