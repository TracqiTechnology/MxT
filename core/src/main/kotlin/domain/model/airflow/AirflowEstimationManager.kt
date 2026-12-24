package domain.model.airflow

import data.contract.Me7LogFileContract
import domain.model.openloopfueling.align.AlignedLogs
import domain.model.openloopfueling.align.OpenLoopPullFilter
import domain.model.openloopfueling.align.OpenLoopPulls

class AirflowEstimationManager(
    minThrottleAngle: Double,
    minRpm: Double,
    minPointsMe7: Int,
    minPointsAfr: Int,
    maxAfr: Double,
    fuelInjectorCubicCentimetersPerMinute: Double,
    numFuelInjectors: Double,
    gasolineGramsPerCubicCentimeter: Double,
    private val tvubDeadTimeMs: Double = 0.0,
    widebandMe75Mode: Boolean = false,
    transportLagMs: Double = 0.0
) {
    private val filter =
        OpenLoopPullFilter(minThrottleAngle, minRpm, minPointsMe7, minPointsAfr, maxAfr, transportLagMs, widebandMe75Mode)
    private val totalFuelFlowGramsPerMinute = fuelInjectorCubicCentimetersPerMinute * numFuelInjectors * gasolineGramsPerCubicCentimeter
    private val estimatedAirflowGramsPerSecondLogs = mutableListOf<MutableList<Double>>()
    private val measuredAirflowGramsPerSecondLogs = mutableListOf<List<Double>>()
    private val measuredRpmLogs = mutableListOf<List<Double>>()

    var airflowEstimation: AirflowEstimation? = null
        private set

    /** Compares the measured airflow with the one the fuel and the AFR give, on every measured pull of [logs]. */
    fun estimate(logs: List<AlignedLogs>) {
        val pulls = logs.flatMap { OpenLoopPulls.measured(it, filter) }

        // Auto-detect kg/h vs g/s on mshfm_w (peak > 650 strongly indicates kg/h rather than g/s)
        val globalMaxMaf = pulls.flatMap { it.me7[Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER].orEmpty() }
            .filter { it.isFinite() }
            .maxOrNull() ?: 0.0
        val mafScale = if (globalMaxMaf > 650.0) 1.0 / 3.6 else 1.0

        for (pull in pulls) {
            val rpm = pull.me7[Me7LogFileContract.Header.RPM_COLUMN_HEADER]!!
            val fuelInjectorOnTime = pull.me7[Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER]!!
            val rawMaf = pull.me7[Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER]!!

            measuredAirflowGramsPerSecondLogs.add(if (mafScale == 1.0) rawMaf else rawMaf.map { it * mafScale })
            measuredRpmLogs.add(rpm)
            estimatedAirflowGramsPerSecondLogs.add(
                getInjectorDutyCycle(rpm, fuelInjectorOnTime).mapIndexedTo(mutableListOf()) { j, dutyCycle ->
                    val totalFuelGramsPerSecond = (dutyCycle * totalFuelFlowGramsPerMinute) / 60
                    totalFuelGramsPerSecond * (pull.measuredAfr[j] ?: Double.NaN)
                }
            )
        }

        airflowEstimation = AirflowEstimation(estimatedAirflowGramsPerSecondLogs, measuredAirflowGramsPerSecondLogs, measuredRpmLogs)
    }

    private fun getInjectorDutyCycle(rpm: List<Double>, fuelInjectorOnTime: List<Double>): List<Double> {
        val deadTime = tvubDeadTimeMs.coerceAtLeast(0.0)
        return rpm.indices.map { i ->
            if (rpm[i] <= 0) {
                0.0
            } else {
                val engineCycleMs = (1 / ((rpm[i] / 2.0) / 60.0)) * 1000
                val effectiveOnTime = (fuelInjectorOnTime[i] - deadTime).coerceAtLeast(0.0)
                effectiveOnTime / engineCycleMs
            }
        }
    }
}
