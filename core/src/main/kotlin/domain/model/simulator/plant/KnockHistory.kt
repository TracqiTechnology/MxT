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
 * On 4,324 cells of one car's held-out pulls, each simulated from the revisions before it, the cells rated high held
 * 91 % of those that then knocked 6° or more and 12 % of those that stayed under 3°.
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
        val near = nearCells(rpm, loadPct) ?: return null
        val spatial = spatialWeights(near, rpm, loadPct)
        val w = localRecencyWeights(near, spatial)
        val newest = near.minOf { it.age }
        val ran = near.indices.filter { near[it].age == newest }
        val wRan = ran.sumOf { spatial[it] }
        val baseTiming = ran.sumOf { spatial[it] * near[it].timing } / wRan
        val timing = baseTiming + timingChangeDeg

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

        // Local ridge regression weighted by spatial proximity and newer local evidence, with non-negative
        // slopes held toward zero so quiet, flat or confounded histories do not invent knock slopes. When
        // near cells vary by no more than real log scatter in timing, load and IAT, return the newest
        // revision's retard directly rather than fitting a slope or blending with older revisions.
        val flatInputs = near.maxOf { it.timing } - near.minOf { it.timing } <= FLAT_TIMING_DEG &&
            near.maxOf { it.load } - near.minOf { it.load } <= FLAT_LOAD_PCT &&
            near.maxOf { it.iat } - near.minOf { it.iat } <= FLAT_IAT_C
        val retard = if (flatInputs) {
            (ran.sumOf { spatial[it] * near[it].maxRetard } / wRan).coerceIn(0.0, 15.0)
        } else {
            val wSum = w.sum()
            val meanTiming = near.indices.sumOf { w[it] * near[it].timing } / wSum
            val meanLoad = near.indices.sumOf { w[it] * near[it].load } / wSum
            val meanIat = near.indices.sumOf { w[it] * near[it].iat } / wSum
            val meanRetard = near.indices.sumOf { w[it] * near[it].maxRetard } / wSum
            val beta = solveNonNegativeSlopes(near, w, meanTiming, meanLoad, meanIat, meanRetard)
            (
                meanRetard +
                    beta[0] * (timing - meanTiming) +
                    beta[1] * (loadPct - meanLoad) / 10.0 +
                    beta[2] * (iatC - meanIat) / 10.0
                ).coerceIn(0.0, 15.0)
        }
        val asLoaded = near.filter { it.load >= loadPct - UNTRIED_LOAD }
        return Expectation(retard, asLoaded.isEmpty() || timing > asLoaded.maxOf { it.timing } + UNTRIED_TIMING_DEG, heldAsLogged)
    }

    /**
     * Cautious retard estimate used only for risk rating, keeping usual engine slopes when local pulls are sparse
     * or flat so high-risk flags do not miss pulls that subsequently knock.
     */
    internal fun ratingRetard(
        rpm: Double,
        loadPct: Double,
        timingChangeDeg: Double,
        iatC: Double
    ): Double? {
        val near = nearCells(rpm, loadPct) ?: return null
        val spatial = spatialWeights(near, rpm, loadPct)
        val w = DoubleArray(near.size) { spatial[it] * 0.5.pow(near[it].age / RATING_AGE_HALF_LIFE) }
        val newest = near.minOf { it.age }
        val ran = near.indices.filter { near[it].age == newest }
        val timing = ran.sumOf { w[it] * near[it].timing } / ran.sumOf { w[it] } + timingChangeDeg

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
            a[r][r] += RATING_HOLD[r]
            b[r] += RATING_HOLD[r] * RATING_USUAL[r]
        }
        return LUDecomposition(Array2DRowRealMatrix(a, false)).solver.solve(ArrayRealVector(b, false))
            .getEntry(0).coerceIn(0.0, 15.0)
    }

    private fun nearCells(rpm: Double, loadPct: Double): List<Cell>? =
        cells.filter { abs(it.rpm - rpm) <= CELL_RPM && abs(it.load - loadPct) <= NEAR_LOAD }
            .takeIf { it.size >= MIN_CELLS }

    private fun spatialWeights(near: List<Cell>, rpm: Double, loadPct: Double): DoubleArray =
        DoubleArray(near.size) {
            val c = near[it]
            exp(-0.5 * ((c.load - loadPct) / 20.0).pow(2) - 0.5 * ((c.rpm - rpm) / 350.0).pow(2))
        }

    /**
     * Decays older revisions by the spatial weight of newer near cells: a revision with several pulls near
     * `(rpm, load)` dominates older history, while a sparse single-pull revision pools with earlier ones.
     */
    private fun localRecencyWeights(near: List<Cell>, spatial: DoubleArray): DoubleArray {
        val weightByAge = sortedMapOf<Int, Double>()
        for (i in near.indices) {
            val age = near[i].age
            weightByAge[age] = (weightByAge[age] ?: 0.0) + spatial[i]
        }
        val newerWeightByAge = HashMap<Int, Double>(weightByAge.size)
        var acc = 0.0
        for ((age, weight) in weightByAge) {
            newerWeightByAge[age] = acc
            acc += weight
        }
        return DoubleArray(near.size) { spatial[it] * 0.5.pow(newerWeightByAge.getValue(near[it].age) / LOCAL_WEIGHT_HALF_LIFE) }
    }

    private fun solveNonNegativeSlopes(
        near: List<Cell>,
        w: DoubleArray,
        baseTiming: Double,
        baseLoad: Double,
        baseIat: Double,
        baseRetard: Double
    ): DoubleArray {
        val xtx = Array(3) { DoubleArray(3) }
        val xty = DoubleArray(3)
        for (i in near.indices) {
            val c = near[i]
            val dx = doubleArrayOf(c.timing - baseTiming, (c.load - baseLoad) / 10.0, (c.iat - baseIat) / 10.0)
            val dy = c.maxRetard - baseRetard
            for (r in 0..2) {
                xty[r] += w[i] * dx[r] * dy
                for (k in 0..2) xtx[r][k] += w[i] * dx[r] * dx[k]
            }
        }
        for (r in 0..2) xtx[r][r] += SLOPE_HOLD[r]

        val active = booleanArrayOf(true, true, true)
        while (true) {
            val idx = (0..2).filter { active[it] }
            if (idx.isEmpty()) return DoubleArray(3)
            val m = idx.size
            val a = Array(m) { r -> DoubleArray(m) { k -> xtx[idx[r]][idx[k]] } }
            val b = DoubleArray(m) { r -> xty[idx[r]] }
            val sol = LUDecomposition(Array2DRowRealMatrix(a, false)).solver.solve(ArrayRealVector(b, false))
            var worstIdx = -1
            var worstVal = 0.0
            for (r in 0 until m) {
                val v = sol.getEntry(r)
                if (v < worstVal) {
                    worstVal = v
                    worstIdx = idx[r]
                }
            }
            if (worstIdx < 0) {
                return DoubleArray(3).also { out ->
                    for (r in 0 until m) out[idx[r]] = sol.getEntry(r)
                }
            }
            active[worstIdx] = false
        }
    }

    companion object {
        internal const val CELL_RPM = 500.0
        private const val NEAR_LOAD = 40.0
        private const val MIN_CELLS = 8
        private const val MIN_CELL_ROWS = 4
        private const val UNTRIED_LOAD = 15.0
        private const val UNTRIED_TIMING_DEG = 2.5

        /** Effective local-weight half-life and zero-prior slope holds (timing, load/10, IAT/10) for expected knock. */
        private const val LOCAL_WEIGHT_HALF_LIFE = 2.0
        private const val FLAT_TIMING_DEG = 0.75
        private const val FLAT_LOAD_PCT = 5.0
        private const val FLAT_IAT_C = 5.0
        private val SLOPE_HOLD = doubleArrayOf(1.0, 2.0, 2.0)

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

        /** Cautious rating-only prior slopes (per degree timing, per 10 % load, per 10 °C IAT) and ridge weights. */
        private const val RATING_AGE_HALF_LIFE = 8.0
        private val RATING_USUAL = doubleArrayOf(0.0, 0.5, 0.2, 0.1)
        private val RATING_HOLD = doubleArrayOf(1e-6, 3.0, 1.0, 1.0)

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
