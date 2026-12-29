package domain.model.ldrpid

import data.logs.BoostAgreement
import kotlin.math.roundToInt

object FixedDutySweep {
    const val DUTY_STEP = 5
    const val MAX_RUN_GAP = 10
    private const val MAX_SWEEP_GOAL = 50
    private const val MIN_MEASURED_RPM_ROWS = 3

    data class State(
        val reach: Int,
        val goal: Int,
        val complete: Boolean,
        val runs: List<Int>,
        val columns: Map<Int, Int>,
        val lo: Int,
        val hi: Int,
        val next: Int,
        val highestLogged: Int = reach
    )

    /** Run samples are counted only in the column for the duty that was held in that revision's BIN. */
    fun of(
        runColumns: Map<Int, IntArray>,
        otherColumns: IntArray,
        dutyAxis: Array<Double>,
        chosen: Int? = null,
        preferredDutyAxis: Array<Double> = dutyAxis
    ): State {
        val columns = dutyAxis.indices.associateBy { dutyAxis[it].roundToInt() }
        val runs = runColumns.keys.filter { it in 0..95 && it % DUTY_STEP == 0 &&
            it in columns && runColumns.getValue(it).count { count -> count >= BoostAgreement.MIN_ROWS_PER_CELL } >=
            MIN_MEASURED_RPM_ROWS
        }.sorted()
        val olderDuties = columns.keys.filter { otherColumns.getOrNull(columns.getValue(it))?.let { rows ->
            rows >= MIN_MEASURED_RPM_ROWS
        } == true }
        val highestLogged = (runs + olderDuties).maxOrNull() ?: -1
        val goal = olderDuties.filter { it > 0 }.minOrNull()?.let { minOf(MAX_SWEEP_GOAL, it - MAX_RUN_GAP) } ?: MAX_SWEEP_GOAL
        if (highestLogged < 0) return State(-1, goal, false, runs, columns, 0, 0, 0, -1)
        val hasBaseline = 0 in runs || 0 in olderDuties
        var reach = if (hasBaseline) 0 else -1
        if (hasBaseline) {
            for (duty in runs) {
                if (duty > reach + MAX_RUN_GAP) break
                reach = duty
            }
        }
        val lo = 0
        val hi = minOf(95, highestLogged + MAX_RUN_GAP)
        val defaultNext = if (reach < 0) {
            0
        } else {
            val stepLo = minOf(95, reach + DUTY_STEP)
            val stepHi = minOf(hi, reach + MAX_RUN_GAP)
            val preferred = (stepLo..stepHi step DUTY_STEP).lastOrNull { duty ->
                duty <= maxOf(goal, stepLo) && preferredDutyAxis.any { kotlin.math.abs(it - duty) < 0.01 }
            }
            preferred ?: if (goal <= stepLo) stepLo else stepHi
        }
        val next = chosen?.takeIf { it % DUTY_STEP == 0 }?.coerceIn(lo, hi) ?: defaultNext
        return State(reach, goal, reach >= 0 && reach >= goal, runs, columns, lo, hi, next, highestLogged)
    }
}
