package domain.model.simulator.plant

import org.apache.commons.math3.linear.Array2DRowRealMatrix
import org.apache.commons.math3.linear.ArrayRealVector
import org.apache.commons.math3.linear.LUDecomposition
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** The full-pedal pulls logged on one revision of the car. */
data class RevisionPulls(val revision: Int, val pulls: List<LoggedWotPull>)

/**
 * How the turbo builds boost and where the wastegate holds it.
 *
 * Until boost reaches the pressure that opens the wastegate the duty does nothing: boost climbs at a rate set by engine
 * speed and by the boost already there. That is why a pull in 2nd gear, which passes the same speeds in half the time,
 * makes far less boost at each of them than one in 3rd. From there on the wastegate pulls boost towards its spring
 * pressure plus what the duty adds. The slower of the two sets the pace.
 */
class TurboDynamics internal constructor(private val theta: DoubleArray) {

    /** Boost (mbar over ambient) the wastegate holds at [wgdcPct]. */
    fun gateBoostMbar(rpm: Double, wgdcPct: Double, iatC: Double = REFERENCE_IAT_C): Double =
        (at(SPRING, rpm) + at(GAIN, rpm) * (wgdcPct / 100.0).coerceIn(0.0, 1.0)) * 1000.0 * exp(theta[GATE_IAT] * warmth(iatC))

    /** How fast boost climbs (mbar/s) at [absMbar] with the wastegate shut. */
    fun spoolMbarPerSec(rpm: Double, absMbar: Double, iatC: Double = REFERENCE_IAT_C): Double =
        exp(at(SPOOL, rpm) + theta[SPOOL_IAT] * warmth(iatC)) * (max(absMbar, 300.0) / SPOOL_AT_MBAR).pow(theta[SPOOL_PRESSURE])

    /** How much boost (mbar) one % of duty adds. */
    fun gainMbarPerPct(rpm: Double, iatC: Double = REFERENCE_IAT_C): Double = at(GAIN, rpm) * 10.0 * exp(theta[GATE_IAT] * warmth(iatC))

    /**
     * The boost [dtSec] after [boostMbar]. [flowShare] is the part of the air an open throttle would let through: the exhaust
     * drives the turbine with the cube of its flow, so a closing throttle slows the turbo down.
     */
    fun next(boostMbar: Double, rpm: Double, wgdcPct: Double, baroMbar: Double, iatC: Double, dtSec: Double, flowShare: Double = 1.0): Double {
        val steps = kotlin.math.ceil(dtSec / MAX_STEP_SEC).toInt().coerceAtLeast(1)
        var boost = boostMbar
        repeat(steps) {
            val spool = spoolMbarPerSec(rpm, baroMbar + boost, iatC) * flowShare.pow(3)
            val gate = (gateBoostMbar(rpm, wgdcPct, iatC) - boost) / exp(theta[GATE_TAU])
            boost = (boost + slower(spool, gate) * dtSec / steps).coerceIn(MIN_BOOST, MAX_BOOST)
        }
        return boost
    }

    /** The turbo when nothing the ECU commands moves the wastegate: held where it is at [wgdcPct]. */
    internal fun fixedAt(wgdcPct: Double): TurboDynamics = TurboDynamics(theta.copyOf().also {
        for (k in 0 until KNOTS.size) {
            it[SPRING + k] += it[GAIN + k] * wgdcPct / 100.0
            it[GAIN + k] = 0.0
        }
    })

    private fun at(first: Int, rpm: Double): Double {
        val r = rpm.coerceIn(KNOTS.first(), KNOTS.last())
        val j = knotBelow(r)
        val f = (r - KNOTS[j]) / (KNOTS[j + 1] - KNOTS[j])
        return theta[first + j] * (1 - f) + theta[first + j + 1] * f
    }

    /** One pull as the fit needs it. Rows without duty or pressure are left out. */
    private class Trace(pull: LoggedWotPull, val weight: Double) {
        private val rows = pull.samples.filter {
            it.rpm.isFinite() && it.wgdcPct.isFinite() && it.actualMapMbar.isFinite() && it.baroMbar.isFinite() && it.timeSec.isFinite()
        }
        val size = rows.size
        val boost = DoubleArray(size) { rows[it].actualMapMbar - rows[it].baroMbar }
        val baro = DoubleArray(size) { rows[it].baroMbar }
        val duty = DoubleArray(size) { (rows[it].wgdcPct / 100.0).coerceIn(0.0, 1.0) }
        val warm = DoubleArray(size) { warmth(rows[it].iatC.takeIf(Double::isFinite) ?: REFERENCE_IAT_C) }
        val knot = IntArray(size)
        val share = DoubleArray(size)
        val dt = DoubleArray(size) { if (it == 0) 0.0 else (rows[it].timeSec - rows[it - 1].timeSec).coerceIn(0.005, 0.25) }

        init {
            for (i in 0 until size) {
                val r = rows[i].rpm.coerceIn(KNOTS.first(), KNOTS.last())
                knot[i] = knotBelow(r)
                share[i] = (r - KNOTS[knot[i]]) / (KNOTS[knot[i] + 1] - KNOTS[knot[i]])
            }
        }

        /** Boost over the pull from its first row on, by the model alone. */
        fun run(t: DoubleArray, out: DoubleArray) {
            val tau = exp(t[GATE_TAU])
            var b = boost[0]
            out[0] = b
            for (i in 1 until size) {
                val q = i - 1
                val j = knot[q]
                val f = share[q]
                val spool = exp(t[SPOOL + j] * (1 - f) + t[SPOOL + j + 1] * f + t[SPOOL_IAT] * warm[q]) *
                    (max(baro[q] + b, 300.0) / SPOOL_AT_MBAR).pow(t[SPOOL_PRESSURE])
                val gate = ((t[SPRING + j] * (1 - f) + t[SPRING + j + 1] * f) + (t[GAIN + j] * (1 - f) + t[GAIN + j + 1] * f) * duty[q]) *
                    1000.0 * exp(t[GATE_IAT] * warm[q])
                b = (b + slower(spool, (gate - b) / tau) * dt[i]).coerceIn(MIN_BOOST, MAX_BOOST)
                out[i] = b
            }
        }
    }

    companion object {
        const val REFERENCE_IAT_C = 25.0

        /** Older revisions than this say little about the turbo on the car now. */
        const val MAX_REVISIONS = 12
        private const val HALF_LIFE_REVISIONS = 4.0
        private const val MAX_PULLS = 60

        private val KNOTS = doubleArrayOf(2000.0, 2750.0, 3500.0, 4250.0, 5000.0, 5750.0, 6500.0)
        private const val SPOOL_AT_MBAR = 2000.0
        private const val MIN_BOOST = -300.0
        private const val MAX_BOOST = 4500.0
        private const val MAX_STEP_SEC = 0.05

        // theta: ln of the spool rate per knot, its exponent over pressure, spring and duty gain per knot (bar), ln of the
        // wastegate's time constant, and what 10 °C of intake temperature do to the wastegate's pressure and to the spool rate.
        private const val SPOOL = 0
        private const val SPOOL_PRESSURE = 7
        private const val SPRING = 8
        private const val GAIN = 15
        private const val GATE_TAU = 22
        private const val GATE_IAT = 23
        private const val SPOOL_IAT = 24
        private const val SIZE = 25

        /** A K04-sized turbo on a tuned car, which the fit starts from. */
        private val PRIOR = DoubleArray(SIZE).also {
            doubleArrayOf(180.0, 260.0, 420.0, 700.0, 1000.0, 1200.0, 1300.0).forEachIndexed { i, v -> it[SPOOL + i] = ln(v) }
            it[SPOOL_PRESSURE] = 1.0
            for (k in KNOTS.indices) {
                it[SPRING + k] = 0.6
                it[GAIN + k] = 1.8
            }
            it[GATE_TAU] = ln(0.35)
            it[GATE_IAT] = -0.03
            it[SPOOL_IAT] = -0.03
        }

        private fun spread(spool: Double, pressure: Double, spring: Double, gain: Double, tau: Double, gateIat: Double, spoolIat: Double) =
            DoubleArray(SIZE) {
                when {
                    it < SPOOL_PRESSURE -> spool
                    it == SPOOL_PRESSURE -> pressure
                    it < GAIN -> spring
                    it < GATE_TAU -> gain
                    it == GATE_TAU -> tau
                    it == GATE_IAT -> gateIat
                    else -> spoolIat
                }
            }

        private val ANY_TURBO = spread(0.6, 0.6, 0.4, 0.7, 0.5, 0.03, 0.05)

        /** What may change from one revision to the next: hardware moves spool and spring, hardly what duty does. */
        private val SAME_TURBO = spread(0.3, 0.05, 0.4, 0.1, 0.1, 0.005, 0.01)

        /** A pull with fewer rows of duty and pressure shows nothing of the turbo. */
        private const val MIN_ROWS = 10
        private const val HISTORY_PRIOR_WEIGHT = 0.0005
        private const val BASE_PRIOR_WEIGHT = 0.02
        private const val SMOOTHNESS = 0.002
        private const val SCALE_MBAR = 150.0
        private const val OUTLIER_MBAR = 250.0

        /** The turbo of a car without usable logs: a stock one, whose wastegate holds 0.3 bar and makes 0.8 bar at half duty. */
        val DEFAULT = TurboDynamics(PRIOR.copyOf().also {
            for (k in KNOTS.indices) {
                it[SPRING + k] = 0.3
                it[GAIN + k] = 1.0
            }
        })

        /** The revisions of [history] (nearest first) that [fit] learns from: pulls beyond [MAX_PULLS] teach nothing more. */
        fun taughtBy(base: List<LoggedWotPull>, history: List<RevisionPulls>): List<RevisionPulls> {
            var pulls = base.count { Trace(it, 1.0).size >= MIN_ROWS }
            return history.map { r -> r.copy(pulls = r.pulls.filter { Trace(it, 1.0).size >= MIN_ROWS }) }
                .filter { it.pulls.isNotEmpty() }.take(MAX_REVISIONS - 1)
                .takeWhile { r -> (pulls < MAX_PULLS).also { pulls += r.pulls.size } }
        }

        /**
         * The turbo as [base]'s pulls show it, on top of what [history] (nearest revision first) taught: one revision's logs rarely cover enough
         * duties, gears and temperatures to tell what each of them does.
         */
        fun fit(base: List<LoggedWotPull>, history: List<RevisionPulls> = emptyList()): TurboDynamics? {
            fun traces(pulls: List<LoggedWotPull>, weight: Double) = pulls.map { Trace(it, weight) }.filter { it.size >= MIN_ROWS }
            val own = traces(base, 1.0)
            val earlier = taughtBy(base, history)
                .flatMapIndexed { age, r -> traces(r.pulls, 0.5.pow((age + 1) / HALF_LIFE_REVISIONS)) }
            val all = (own + earlier).take(MAX_PULLS)
            if (all.isEmpty()) return null
            val shared = solve(all, PRIOR, ANY_TURBO, HISTORY_PRIOR_WEIGHT, 12)
            return TurboDynamics(if (own.isEmpty() || earlier.isEmpty()) shared else solve(own, shared, SAME_TURBO, BASE_PRIOR_WEIGHT, 8))
        }

        private fun warmth(iatC: Double) = (iatC - REFERENCE_IAT_C) / 10.0

        private fun knotBelow(rpm: Double): Int {
            var j = 0
            while (j < KNOTS.size - 2 && rpm >= KNOTS[j + 1]) j++
            return j
        }

        /** The smaller of two rates, rounded off where they meet. */
        private fun slower(a: Double, b: Double): Double {
            val d = a - b
            return 0.5 * (a + b - sqrt(d * d + 6400.0))
        }

        private val SMOOTH_STARTS = intArrayOf(SPOOL, SPRING, GAIN)

        /** Levenberg–Marquardt on the boost of whole pulls, held to [prior] within [spread] where the logs say nothing. */
        private fun solve(traces: List<Trace>, prior: DoubleArray, spread: DoubleArray, priorWeight: Double, iterations: Int): DoubleArray {
            val total = traces.sumOf { it.weight * it.size }
            val unit = 1.0 / (total * SCALE_MBAR * SCALE_MBAR)
            val runs = traces.map { DoubleArray(it.size) }

            fun cost(t: DoubleArray): Double {
                var sum = 0.0
                traces.forEachIndexed { p, trace ->
                    trace.run(t, runs[p])
                    for (i in 0 until trace.size) {
                        val e = abs(runs[p][i] - trace.boost[i])
                        sum += trace.weight * if (e < OUTLIER_MBAR) e * e else 2 * OUTLIER_MBAR * e - OUTLIER_MBAR * OUTLIER_MBAR
                    }
                }
                var held = 0.0
                for (k in t.indices) held += priorWeight * ((t[k] - prior[k]) / spread[k]).pow(2)
                for (s in SMOOTH_STARTS) for (k in s until s + KNOTS.size - 2) held += SMOOTHNESS * ((t[k] - 2 * t[k + 1] + t[k + 2]) / spread[s]).pow(2)
                return sum * unit + held
            }

            var theta = prior.copyOf()
            var best = cost(theta)
            var damping = 1.0
            for (iteration in 0 until iterations) {
                val a = Array(SIZE) { DoubleArray(SIZE) }
                val g = DoubleArray(SIZE)
                for (trace in traces) {
                    val y = DoubleArray(trace.size).also { trace.run(theta, it) }
                    val slopes = Array(SIZE) { k ->
                        val h = STEP[k]
                        val moved = theta.copyOf().also { it[k] += h }
                        DoubleArray(trace.size).also { trace.run(moved, it); for (i in it.indices) it[i] = (it[i] - y[i]) / h }
                    }
                    for (i in 0 until trace.size) {
                        val e = y[i] - trace.boost[i]
                        val w = trace.weight * unit * if (abs(e) < OUTLIER_MBAR) 1.0 else OUTLIER_MBAR / abs(e)
                        for (r in 0 until SIZE) {
                            val wr = w * slopes[r][i]
                            g[r] += wr * e
                            for (c in r until SIZE) a[r][c] += wr * slopes[c][i]
                        }
                    }
                }
                for (r in 0 until SIZE) for (c in 0 until r) a[r][c] = a[c][r]
                for (k in 0 until SIZE) {
                    a[k][k] += priorWeight / (spread[k] * spread[k])
                    g[k] += priorWeight * (theta[k] - prior[k]) / (spread[k] * spread[k])
                }
                for (s in SMOOTH_STARTS) for (k in s until s + KNOTS.size - 2) {
                    val w = SMOOTHNESS / (spread[s] * spread[s])
                    val bend = theta[k] - 2 * theta[k + 1] + theta[k + 2]
                    for (r in 0..2) {
                        g[k + r] += w * CURVE[r] * bend
                        for (c in 0..2) a[k + r][k + c] += w * CURVE[r] * CURVE[c]
                    }
                }

                var next: DoubleArray? = null
                var nextCost = best
                for (attempt in 0 until 6) {
                    val m = Array2DRowRealMatrix(Array(SIZE) { r -> a[r].copyOf().also { it[r] += damping * a[r][r] } }, false)
                    val step = LUDecomposition(m).solver.solve(ArrayRealVector(g))
                    val t = DoubleArray(SIZE) { theta[it] - step.getEntry(it) }
                    for (k in KNOTS.indices) {
                        t[GAIN + k] = max(t[GAIN + k], MIN_GAIN)
                        t[SPRING + k] = max(t[SPRING + k], 0.0)
                    }
                    t[GATE_TAU] = min(max(t[GATE_TAU], ln(0.08)), ln(1.5))
                    val c = cost(t)
                    if (c < best) {
                        next = t
                        nextCost = c
                        break
                    }
                    damping *= 4
                }
                if (next == null) break
                val settled = best - nextCost < 1e-3 * best
                theta = next
                best = nextCost
                damping = max(damping / 5, 1e-3)
                if (settled) break
            }
            return theta
        }

        /** More duty never makes less boost (bar per 100 % of duty). */
        private const val MIN_GAIN = 0.2
        private val CURVE = doubleArrayOf(1.0, -2.0, 1.0)
        private val STEP = DoubleArray(SIZE) { if (it < GATE_TAU) 0.02 else if (it == GATE_TAU) 0.03 else 0.005 }
    }
}
