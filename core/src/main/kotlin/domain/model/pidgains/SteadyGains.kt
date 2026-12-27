package domain.model.pidgains

import domain.math.map.Map3d

/**
 * Steady-state Ziegler-Nichols PID gains from an oscillation run.
 *
 * Citations:
 * - ME7 `me7/me7-raw.txt` 144459-144468 (`LDRQ0S = 0.4 * Kkrit`, `LDRSTQ1/LDRQ1ST = 0.5 * Kkrit * T0 / Tkrit`, `T0 = 0.05 s`)
 * - MED17 `med17/Funktionsrahmen_MED17.1.62_audiR5TFSI_EA855EVOSPORT.txt` 108923-108931
 */
object SteadyGains {
    /** Sample time `T0` documented in both ME7 (`144467`) and MED17 (`108931`) Funktionsrahmen. */
    const val DEFAULT_SAMPLE_TIME_SEC = 0.05

    data class Result(val steadyP: Double, val steadyI: Double?)

    fun fromOscillation(
        criticalGain: Double,
        periodSec: Double,
        sampleTimeSec: Double = DEFAULT_SAMPLE_TIME_SEC
    ): Result? {
        if (!criticalGain.isFinite() || criticalGain <= 0.0) return null
        if (!periodSec.isFinite() || periodSec <= 0.0) return null
        if (!sampleTimeSec.isFinite() || sampleTimeSec <= 0.0) return null
        return Result(
            steadyP = 0.4 * criticalGain,
            steadyI = 0.5 * criticalGain * sampleTimeSec / periodSec
        )
    }

    /** Returns a copy of [map] with [value] placed in every cell (FR applies the same value over rpm). */
    fun filled(map: Map3d, value: Double): Map3d {
        val nextZ = Array(map.zAxis.size) { row ->
            Array(map.zAxis[row].size) { value }
        }
        return Map3d(map.xAxis.clone(), map.yAxis.clone(), nextZ)
    }
}
