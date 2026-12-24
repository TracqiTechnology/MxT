package domain.model.simulator.plant

import org.apache.commons.math3.linear.Array2DRowRealMatrix
import org.apache.commons.math3.linear.ArrayRealVector
import org.apache.commons.math3.linear.LUDecomposition
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * What the car's logged pulls say about knock: how much timing the ECU pulled at each speed, load, timing and intake
 * temperature. [expectedRetard] reads the same off them for a pull that has not been driven.
 *
 * On 4,352 cells of one S4's pulls, each simulated from the revisions before it, the cells rated high held 75 % of those
 * that then knocked 6° or more and 6 % of those that stayed under 3°.
 */
class KnockHistory private constructor(private val cells: List<Cell>) {

    /** One pull over 500 rpm. [timing] is what the maps asked for, before the retard. */
    private class Cell(val age: Int, val rpm: Double, val load: Double, val timing: Double, val iat: Double, val maxRetard: Double)

    /**
     * [untried] when none of the pulls near had such a load, or none at such a load had such a timing: that they did not
     * knock says nothing about it.
     */
    data class Expectation(val retardDeg: Double, val untried: Boolean)

    /**
     * The largest knock retard to expect at [loadPct] with [timingChangeDeg] more timing than the base revision ran
     * there; null when too few pulls went near.
     */
    fun expectedRetard(rpm: Double, loadPct: Double, timingChangeDeg: Double, iatC: Double): Expectation? {
        val near = cells.filter { abs(it.rpm - rpm) <= CELL_RPM && abs(it.load - loadPct) <= NEAR_LOAD }
        if (near.size < MIN_CELLS) return null
        val w = DoubleArray(near.size) {
            val c = near[it]
            exp(-0.5 * ((c.load - loadPct) / 20.0).pow(2) - 0.5 * ((c.rpm - rpm) / 350.0).pow(2)) * 0.5.pow(c.age / 8.0)
        }
        val newest = near.minOf { it.age }
        val ran = near.indices.filter { near[it].age == newest }
        val timing = ran.sumOf { w[it] * near[it].timing } / ran.sumOf { w[it] } + timingChangeDeg

        // Local ridge regression around the point asked for, held to what an engine usually does per unit.
        val a = Array(4) { DoubleArray(4) }
        val b = DoubleArray(4)
        for (i in near.indices) {
            val c = near[i]
            val x = doubleArrayOf(1.0, c.timing - timing, (c.load - loadPct) / 10.0, (c.iat - iatC) / 10.0)
            for (r in 0..3) {
                b[r] += w[i] * x[r] * c.maxRetard
                for (k in 0..3) a[r][k] += w[i] * x[r] * x[k]
            }
        }
        for (r in 0..3) {
            a[r][r] += HOLD[r]
            b[r] += HOLD[r] * USUAL[r]
        }
        val retard = LUDecomposition(Array2DRowRealMatrix(a, false)).solver.solve(ArrayRealVector(b, false)).getEntry(0).coerceIn(0.0, 15.0)
        val asLoaded = near.filter { it.load >= loadPct - UNTRIED_LOAD }
        return Expectation(retard, asLoaded.isEmpty() || timing > asLoaded.maxOf { it.timing } + UNTRIED_TIMING_DEG)
    }

    companion object {
        private const val CELL_RPM = 500.0
        private const val NEAR_LOAD = 40.0
        private const val MIN_CELLS = 8
        private const val UNTRIED_LOAD = 15.0
        private const val UNTRIED_TIMING_DEG = 2.5

        /** Degrees of retard per degree of timing, per 10 % load and per 10 °C, and how firmly the fit is held to them. */
        private val USUAL = doubleArrayOf(0.0, 0.5, 0.2, 0.1)
        private val HOLD = doubleArrayOf(1e-6, 3.0, 1.0, 1.0)

        /** [pulls] of the base revision first, then of the ones nearest to it. */
        fun of(pulls: List<List<LoggedWotPull>>): KnockHistory = KnockHistory(
            pulls.flatMapIndexed { age, ofRevision ->
                ofRevision.flatMap { pull ->
                    pull.samples.filter { it.knockLogged && it.actualLoadPct.isFinite() && it.timingDeg.isFinite() && it.rpm >= 2250.0 }
                        .groupBy { (it.rpm / CELL_RPM).roundToInt() }.filterValues { it.size >= 4 }
                        .map { (speed, rows) ->
                            Cell(
                                age, speed * CELL_RPM, median(rows) { it.actualLoadPct }, median(rows) { it.timingDeg + it.meanKnockRetardDeg },
                                median(rows) { it.iatC }, rows.maxOf { it.maxKnockRetardDeg }
                            )
                        }
                }
            }
        )

        private fun median(rows: List<EngineLogSample>, of: (EngineLogSample) -> Double): Double =
            rows.map(of).sorted().let { (it[(it.size - 1) / 2] + it[it.size / 2]) / 2 }
    }
}
