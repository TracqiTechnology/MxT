package domain.model.ldrpid

import domain.math.map.Map3d
import domain.model.ldrpid.BoostRunMaps.CutKind
import domain.model.ldrpid.FixedDutyRun.CutChange
import domain.model.simulator.plant.EcuCalibrationSnapshot
import kotlin.math.ceil

object OverboostCut {
    /** Each row is predicted from measured duties up to the logged anchor. Pressure is physical hPa over ambient. */
    fun predictedByRpm(
        duty: Int,
        measured: Map3d,
        counts: Array<IntArray>,
        sweep: FixedDutySweep.State
    ): Map<Double, Double> {
        val anchor = if (sweep.reach >= 0 && duty <= sweep.reach + FixedDutySweep.MAX_RUN_GAP) {
            sweep.reach
        } else {
            sweep.highestLogged
        }
        if (anchor < 0) return emptyMap()
        val measuredDuties = if (anchor == sweep.reach) {
            (sweep.runs + 0).distinct().filter { it <= anchor }.sorted()
        } else {
            sweep.columns.keys.filter { it <= anchor }.sorted()
        }
        return buildMap {
            measured.yAxis.forEachIndexed { row, rpm ->
                fun boost(at: Int): Double? {
                    val column = sweep.columns[at] ?: return null
                    if (counts[row][column] < 3) return null
                    return measured.zAxis[row][column].takeIf { it.isFinite() }
                }
                val baseDuty = measuredDuties.lastOrNull { it <= duty && boost(it) != null }
                    ?: anchor.takeIf { boost(it) != null }
                    ?: return@forEachIndexed
                val last = requireNotNull(boost(baseDuty))
                val prior = measuredDuties.lastOrNull { it < baseDuty && boost(it) != null }
                val slope = if (prior == null) 0.0 else (last - requireNotNull(boost(prior))) / (baseDuty - prior)
                put(rpm, last + slope.coerceAtLeast(0.0) * (duty - baseDuty))
            }
        }
    }

    fun forRun(
        duty: Int,
        measured: Map3d,
        counts: Array<IntArray>,
        request: List<BoostTracking.Row>,
        sweep: FixedDutySweep.State,
        original: Map3d,
        current: Map3d = original,
        hpaPerUnit: Double = 1.0,
        storeAtLeast: (Double) -> Double
    ): CutChange? {
        if (duty == 0 || sweep.highestLogged < 0) return null
        val prediction = predictedByRpm(duty, measured, counts, sweep)
        val overRequest = request.mapNotNull { row ->
            val actual = prediction[row.rpm] ?: return@mapNotNull null
            val target = row.requested ?: return@mapNotNull null
            (actual - target).takeIf { it.isFinite() }
        }.maxOrNull() ?: return null
        val needed = ceil((overRequest + 150.0) / 10.0) * 10.0 / hpaPerUnit
        val stored = if (original.zAxis.any { row -> row.any { it < needed } }) storeAtLeast(needed) else needed
        val intended = Map3d(original.xAxis, original.yAxis, original.zAxis.map { row ->
            row.map { maxOf(it, stored) }.toTypedArray()
        }.toTypedArray())
        if (intended == current) return null
        return CutChange(
            intended,
            current.zAxis.minOf { it.min() } * hpaPerUnit,
            intended.zAxis.minOf { it.min() } * hpaPerUnit
        )
    }

    /** ME7 Funktionsrahmen line 146010; MED17 Funktionsrahmen lines 107399–107402. */
    fun fromBaseBoost(
        kind: CutKind,
        original: Map3d,
        baseBoostAbsByRpm: Map<Double, Double>,
        hpaPerRequestUnit: Double = 1.0,
        hpaPerCutUnit: Double = 1.0
    ): Map3d? {
        val highest = baseBoostAbsByRpm.values.maxOrNull() ?: return null
        if (kind == CutKind.UNKNOWN_AXIS) return null
        val rpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(original)
        val proposed = Map3d(original)
        for (row in proposed.zAxis.indices) {
            for (column in proposed.zAxis[row].indices) {
                val x = original.xAxis.getOrNull(column)
                val y = original.yAxis.getOrNull(row)
                val boost = if (kind == CutKind.OVER_REQUEST_BY_RPM_AND_REQUEST) {
                    val rpm = (if (rpmOnX) x else y) ?: continue
                    interpolateSweepRpm(baseBoostAbsByRpm, rpm) ?: continue
                } else highest
                val request = when (kind) {
                    CutKind.OVER_REQUEST_BY_RPM_AND_REQUEST -> if (rpmOnX) y else x
                    else -> if (original.xAxis.size > 1) x else y
                } ?: continue
                val threshold = if (kind == CutKind.OVER_REQUEST_BY_REQUEST_OVER_BASE) 0.0 else boost
                val cut = if (request * hpaPerRequestUnit <= threshold) boost - 500.0 else 350.0
                proposed.zAxis[row][column] = cut / hpaPerCutUnit
            }
        }
        return proposed
    }
}

/** An RPM rule can interpolate between samples, but must preserve the original outside their range. */
internal fun interpolateSweepRpm(samples: Map<Double, Double>, rpm: Double): Double? {
    samples[rpm]?.let { return it }
    val lower = samples.keys.filter { it < rpm }.maxOrNull() ?: return null
    val upper = samples.keys.filter { it > rpm }.minOrNull() ?: return null
    val low = samples.getValue(lower)
    return low + (samples.getValue(upper) - low) * (rpm - lower) / (upper - lower)
}
