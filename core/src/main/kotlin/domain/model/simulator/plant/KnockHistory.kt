package domain.model.simulator.plant

import org.apache.commons.math3.linear.Array2DRowRealMatrix
import org.apache.commons.math3.linear.ArrayRealVector
import org.apache.commons.math3.linear.LUDecomposition
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt

/** Mixture and fuel inputs to [KnockHistory.expectedRetard] beyond load, timing and intake temperature. */
enum class KnockInput { LAMBDA, ETHANOL }

/**
 * What the car's logged pulls say about knock: how much timing the ECU pulled at each speed, load, timing and intake
 * temperature. [expectedRetard] reads the same off them for a pull that has not been driven.
 *
 * On 4,352 cells of one S4's pulls, each simulated from the revisions before it, the cells rated high held 75 % of those
 * that then knocked 6° or more and 6 % of those that stayed under 3°.
 * Measured lambda as an input predicted later revisions worse than the fit without it, and no car had pulls that tell
 * ethanol's effect.
 */
class KnockHistory private constructor(private val cells: List<Cell>) {

    /** One pull over 500 rpm. [timing] is what the maps asked for, before the retard. */
    private class Cell(
        val age: Int,
        val rpm: Double,
        val load: Double,
        val timing: Double,
        val iat: Double,
        val maxRetard: Double,
        val ethanol: Double
    )

    /**
     * [untried] when none of the pulls near had such a load, or none at such a load had such a timing: that they did not
     * knock says nothing about it. [heldAsLogged] names any mixture or fuel input that differs from the logs without
     * being accounted for in [retardDeg].
     */
    data class Expectation(
        val retardDeg: Double,
        val untried: Boolean,
        val heldAsLogged: Set<KnockInput> = emptySet()
    )

    /**
     * The largest knock retard to expect at [loadPct] with [timingChangeDeg] more timing than the base revision ran
     * there; null when too few pulls went near.
     *
     * [lambdaChange] is the candidate's predicted lambda minus the base BIN's predicted lambda at this step (NaN when
     * absent). [ethanolPct] is a what-if ethanol content override (NaN when no what-if is set); [refEthanolPct] is the
     * plant's reference ethanol when no near cell logged ethanol.
     */
    fun expectedRetard(
        rpm: Double,
        loadPct: Double,
        timingChangeDeg: Double,
        iatC: Double,
        lambdaChange: Double = Double.NaN,
        ethanolPct: Double = Double.NaN,
        refEthanolPct: Double = Double.NaN
    ): Expectation? {
        val near = cells.filter { abs(it.rpm - rpm) <= CELL_RPM && abs(it.load - loadPct) <= NEAR_LOAD }
        if (near.size < MIN_CELLS) return null
        val w = DoubleArray(near.size) {
            val c = near[it]
            exp(-0.5 * ((c.load - loadPct) / 20.0).pow(2) - 0.5 * ((c.rpm - rpm) / 350.0).pow(2)) * 0.5.pow(c.age / 8.0)
        }
        val newest = near.minOf { it.age }
        val ran = near.indices.filter { near[it].age == newest }
        val timing = ran.sumOf { w[it] * near[it].timing } / ran.sumOf { w[it] } + timingChangeDeg

        val lambdaDiffers = lambdaChange.isFinite() && abs(lambdaChange) > LAMBDA_THRESHOLD
        val ethanolDiffers = if (ethanolPct.isFinite()) {
            val loggedEthanol = loggedEthanolMean(near, w)
            val baselineEthanol = if (loggedEthanol.isFinite()) loggedEthanol else refEthanolPct
            if (baselineEthanol.isFinite()) abs(ethanolPct - baselineEthanol) > ETHANOL_THRESHOLD_PCT else true
        } else {
            false
        }
        val heldAsLogged = buildSet {
            if (lambdaDiffers) add(KnockInput.LAMBDA)
            if (ethanolDiffers) add(KnockInput.ETHANOL)
        }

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
        return Expectation(retard, asLoaded.isEmpty() || timing > asLoaded.maxOf { it.timing } + UNTRIED_TIMING_DEG, heldAsLogged)
    }

    companion object {
        private const val CELL_RPM = 500.0
        private const val NEAR_LOAD = 40.0
        private const val MIN_CELLS = 8
        private const val MIN_CELL_ROWS = 4
        private const val UNTRIED_LOAD = 15.0
        private const val UNTRIED_TIMING_DEG = 2.5

        /**
         * Minimum shift in lambda from the base BIN to flag that expected knock holds lambda as logged:
         * full tolerance band of a Bosch LSU 4.9 wideband at rich WOT mixture (0.80 ± 0.01 λ, Bosch Motorsport datasheet).
         */
        const val LAMBDA_THRESHOLD = 0.02

        /**
         * Minimum shift in what-if ethanol content from logged or reference fuel to flag that expected knock holds
         * ethanol as logged: stated accuracy of a Continental flex-fuel sensor (±5 % points, GM 13577429 / SE1004S).
         */
        const val ETHANOL_THRESHOLD_PCT = 5.0

        /** Degrees of retard per degree of timing, per 10 % load and per 10 °C, and how firmly the fit is held to them. */
        private val USUAL = doubleArrayOf(0.0, 0.5, 0.2, 0.1)
        private val HOLD = doubleArrayOf(1e-6, 3.0, 1.0, 1.0)

        /** [pulls] of the base revision first, then of the ones nearest to it. */
        fun of(pulls: List<List<LoggedWotPull>>): KnockHistory = KnockHistory(
            pulls.flatMapIndexed { age, ofRevision ->
                ofRevision.flatMap { pull ->
                    pull.samples.filter { it.knockLogged && it.actualLoadPct.isFinite() && it.timingDeg.isFinite() && it.rpm >= 2250.0 }
                        .groupBy { (it.rpm / CELL_RPM).roundToInt() }.filterValues { it.size >= MIN_CELL_ROWS }
                        .map { (speed, rows) ->
                            val ethanols = rows.map { it.ethanolPct }.filter { it.isFinite() && it in 0.0..100.0 }
                            Cell(
                                age = age,
                                rpm = speed * CELL_RPM,
                                load = median(rows) { it.actualLoadPct },
                                timing = median(rows) { it.timingDeg + it.meanKnockRetardDeg },
                                iat = median(rows) { it.iatC },
                                maxRetard = rows.maxOf { it.maxKnockRetardDeg },
                                ethanol = if (ethanols.size >= MIN_CELL_ROWS) medianOf(ethanols) else Double.NaN
                            )
                        }
                }
            }
        )

        private fun loggedEthanolMean(near: List<Cell>, w: DoubleArray): Double {
            val indices = near.indices.filter { near[it].ethanol.isFinite() }
            if (indices.isEmpty()) return Double.NaN
            val newestWith = indices.minOf { near[it].age }
            val ranWith = indices.filter { near[it].age == newestWith }
            val wSum = ranWith.sumOf { w[it] }
            return if (wSum > 0.0) ranWith.sumOf { w[it] * near[it].ethanol } / wSum else Double.NaN
        }

        private fun median(rows: List<EngineLogSample>, of: (EngineLogSample) -> Double): Double =
            medianOf(rows.map(of))

        private fun medianOf(values: List<Double>): Double =
            values.sorted().let { (it[(it.size - 1) / 2] + it[it.size / 2]) / 2 }
    }
}
