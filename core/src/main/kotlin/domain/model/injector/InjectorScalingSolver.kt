package domain.model.injector

import domain.math.map.Map3d
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/** Minimum effective pulse-width (TEMIN / TEMINVA) diagnostic & recommendation for oversized injectors. */
data class TeminRecommendation(
    val idleLoadPct: Double,
    val krkteMsPerPct: Double,
    val estimatedIdleTeMs: Double,
    val currentTeminMs: Double?,
    val recommendedTeminMs: Double,
    val warning: String?
)

/**
 * Computes KRKTE scaling and TVUB dead time tables for injector swaps.
 *
 * ## ME7 Injection Time Formula
 *
 * From me7-raw.txt line 257427 and 222461–222693:
 *   te = (rk_w + rkte_w) × KRKTE + TVUB(ubat)
 *
 * Where:
 * - rk_w = relative fuel mass (derived from rl_w and lambda corrections)
 * - KRKTE = scalar injector constant [ms/%] (line 222175: "injection valve constant for calculation")
 * - TVUB = voltage-dependent dead time (Ventilverzugszeit) Kennlinie [V → ms]
 *
 * ME7 does NOT have a 2D injection time Kennfeld. There is no "KFTI" map.
 * There is no "KFLFW" injector linearization curve either — ME7 handles
 * minimum pulse width via the TEMIN constant.
 *
 * Note: KFLF ("Lambdakennfeld bei Teillast") is misnamed — it is actually
 * a multiplicative injection correction factor (1.0 = neutral), NOT a lambda target.
 *
 * ## Scaling When Changing Injectors
 *
 * Since KRKTE is a scalar that encodes injector flow rate:
 *   KRKTE_new = KRKTE_old × (old_flow / new_flow) × √(new_press / old_press)
 *
 * The pressure correction uses Bernoulli's principle: flow ∝ √(ΔP).
 * The KRKTE tab already computes the absolute value from first principles;
 * this calculator provides a quick ratio-based cross-check plus TVUB generation.
 *
 * ## TVUB Dead Time
 *
 * ME7's TVUB is a 1D Kennlinie: battery voltage (V) → dead time (ms).
 * Dead time ∝ 1/voltage (solenoid physics).
 * Confirmed in XDF: "Injector on time offset voltage correction" (5 points).
 * Confirmed in me7-raw.txt line 183466: "Ventilverzugszeit TVUB".
 */
object InjectorScalingSolver {

    /**
     * Compute the KRKTE scale factor from old/new injector specs.
     *
     * KRKTE is a scalar constant [ms/%]. Changing injectors requires scaling
     * it by the ratio of old-to-new flow rates, with optional pressure correction.
     *
     * @param oldSpec Old (stock) injector specifications
     * @param newSpec New injector specifications
     * @return KrkteScalingResult with the scale factor, formula, and warnings
     */
    fun computeKrkteScaling(
        oldSpec: InjectorSpec,
        newSpec: InjectorSpec
    ): KrkteScalingResult {
        val warnings = mutableListOf<String>()

        require(oldSpec.flowRateCcPerMin.isFinite() && oldSpec.flowRateCcPerMin > 0.0) {
            "Old injector flow rate must be a finite positive number"
        }
        require(newSpec.flowRateCcPerMin.isFinite() && newSpec.flowRateCcPerMin > 0.0) {
            "New injector flow rate must be a finite positive number"
        }
        require(oldSpec.fuelPressureBar.isFinite() && oldSpec.fuelPressureBar > 0.0) {
            "Old injector fuel pressure must be a finite positive number"
        }
        require(newSpec.fuelPressureBar.isFinite() && newSpec.fuelPressureBar > 0.0) {
            "New injector fuel pressure must be a finite positive number"
        }
        oldSpec.operatingPressureBar?.let { op ->
            require(op.isFinite() && op > 0.0) { "Old operating rail pressure must be a finite positive number" }
        }
        newSpec.operatingPressureBar?.let { op ->
            require(op.isFinite() && op > 0.0) { "New operating rail pressure must be a finite positive number" }
        }
        require(oldSpec.deadTimeMs.isFinite() && oldSpec.deadTimeMs >= 0.0) {
            "Old injector dead time must be a finite non-negative number"
        }
        require(newSpec.deadTimeMs.isFinite() && newSpec.deadTimeMs >= 0.0) {
            "New injector dead time must be a finite non-negative number"
        }

        // Flow ratio: larger injector → smaller KRKTE (more fuel per ms)
        val flowRatio = oldSpec.flowRateCcPerMin / newSpec.flowRateCcPerMin

        // Bernoulli pressure correction:
        // Actual flow Q_actual = Q_rated × √(P_operating / P_rated)
        // ⇒ KRKTE_new / KRKTE_old = (Q_old_rated / Q_new_rated) × √((P_old_op / P_old_rated) × (P_new_rated / P_new_op))
        // When operatingPressureBar is omitted on both specs, rail pressure is unchanged (P_old_op == P_new_op),
        // reducing cleanly to √(P_new_rated / P_old_rated).
        val oldOp = oldSpec.operatingPressureBar ?: oldSpec.fuelPressureBar
        val newOp = newSpec.operatingPressureBar ?: oldOp
        val pressureRatio = (oldOp / oldSpec.fuelPressureBar) * (newSpec.fuelPressureBar / newOp)
        val hasPressureChange = abs(oldOp - oldSpec.fuelPressureBar) > 0.01 ||
            abs(newOp - newSpec.fuelPressureBar) > 0.01 ||
            abs(newSpec.fuelPressureBar - oldSpec.fuelPressureBar) > 0.01
        val pressureCorrection = if (hasPressureChange) sqrt(pressureRatio) else 1.0

        val scaleFactor = flowRatio * pressureCorrection
        require(scaleFactor.isFinite() && scaleFactor > 0.0) {
            "Calculated KRKTE scale factor is not finite"
        }

        if (scaleFactor > 2.0 || scaleFactor < 0.3) {
            warnings.add(
                "Scale factor %.3f is extreme (%.0f cc/min → %.0f cc/min). Verify injector specs.".format(
                    java.util.Locale.ROOT,
                    scaleFactor, oldSpec.flowRateCcPerMin, newSpec.flowRateCcPerMin
                )
            )
        }

        if (abs(oldSpec.deadTimeMs) < 0.001 && abs(newSpec.deadTimeMs) < 0.001) {
            warnings.add(
                "Dead times are both zero. Provide TVUB values from the injector " +
                    "data sheet for best accuracy."
            )
        }

        if (newSpec.flowRateCcPerMin > oldSpec.flowRateCcPerMin * 2.5) {
            warnings.add(
                "New injectors are >2.5× larger than stock. At idle the effective " +
                    "pulse width (te = ti − TVUB) may fall below TEMIN. Check idle stability."
            )
        }

        return KrkteScalingResult(
            scaleFactor = scaleFactor,
            flowRatio = flowRatio,
            pressureCorrection = pressureCorrection,
            oldDeadTimeMs = oldSpec.deadTimeMs,
            newDeadTimeMs = newSpec.deadTimeMs,
            warnings = warnings
        )
    }

    /**
     * Compute TVUB (dead time) table from injector spec voltage/dead-time pairs.
     *
     * ME7's TVUB is a 1D Kennlinie: battery voltage (V) → dead time (ms).
     * The example XDF has 5 voltage points; other BINs may differ.
     *
     * If the spec provides fewer points, this interpolates/extrapolates to fill
     * the target axis. If only a single dead time at 14V is given, it uses the
     * 1/V relationship (dead time ∝ 1/voltage) to estimate the curve.
     *
     * @param spec Injector spec with deadTimeVoltageTable or deadTimeMs
     * @param targetVoltageAxis Optional custom voltage axis. By default 6 to 16 V plus every voltage of the
     *   spec's own table, so that no entered point is lost before [resampleTvubForMap] reads the curve.
     * @return TVUB result with interpolated dead times
     */
    fun computeTvub(
        spec: InjectorSpec,
        targetVoltageAxis: DoubleArray = (listOf(6.0, 8.0, 10.0, 12.0, 14.0, 16.0) + spec.deadTimeVoltageTable.keys)
            .distinct().sorted().toDoubleArray()
    ): TvubResult {
        require(targetVoltageAxis.isNotEmpty()) { "Target voltage axis must not be empty" }
        require(targetVoltageAxis.all { it.isFinite() && it > 0.0 }) {
            "Target voltage axis values must be finite and positive"
        }
        val voltageTable = spec.deadTimeVoltageTable

        if (voltageTable.isEmpty()) {
            // Single dead time value at 14V — estimate curve via 1/V relationship
            require(spec.deadTimeMs.isFinite() && spec.deadTimeMs >= 0.0) {
                "Dead time must be finite and non-negative"
            }
            val refVoltage = 14.0
            val refDeadTime = spec.deadTimeMs
            val deadTimes = DoubleArray(targetVoltageAxis.size) { i ->
                val voltage = targetVoltageAxis[i]
                (refDeadTime * refVoltage / voltage).coerceAtLeast(0.0)
            }
            return TvubResult(targetVoltageAxis, deadTimes)
        }

        for ((voltage, deadTime) in voltageTable) {
            require(voltage.isFinite() && voltage > 0.0) {
                "TVUB voltage must be finite and positive"
            }
            require(deadTime.isFinite() && deadTime >= 0.0) {
                "TVUB dead time must be finite and non-negative"
            }
        }

        // Sort spec data by voltage and interpolate to target axis
        val sortedEntries = voltageTable.entries.sortedBy { it.key }
        val specVoltages = sortedEntries.map { it.key }.toDoubleArray()
        val specDeadTimes = sortedEntries.map { it.value }.toDoubleArray()

        val deadTimes = DoubleArray(targetVoltageAxis.size) { i ->
            interpolate(targetVoltageAxis[i], specVoltages, specDeadTimes)
        }

        return TvubResult(targetVoltageAxis, deadTimes)
    }

    /**
     * Resample a calculated [TvubResult] onto a BIN's native `TVUB` / `TVUBAT` table voltage axis
     * and return a Z-only [Map3d] with the exact shape of [targetMap.zAxis] ready for [data.writer.BinWriter].
     */
    fun resampleTvubForMap(tvubResult: TvubResult, targetMap: Map3d): Map3d {
        require(targetMap.zAxis.isNotEmpty() && targetMap.zAxis[0].isNotEmpty()) {
            "Target TVUB map has empty Z data"
        }
        val rows = targetMap.zAxis.size
        val cols = targetMap.zAxis[0].size
        val isColumnVector = rows > 1 && cols == 1
        val nativeVoltages = if (isColumnVector) {
            DoubleArray(targetMap.yAxis.size) { targetMap.yAxis[it] }
        } else {
            DoubleArray(targetMap.xAxis.size) { targetMap.xAxis[it] }
        }
        val xs = tvubResult.voltageAxis
        val ys = tvubResult.deadTimes
        val outZ = if (isColumnVector) {
            Array(rows) { r ->
                val v = nativeVoltages.getOrElse(r) { 14.0 }
                arrayOf(interpolate(v, xs, ys).coerceAtLeast(0.0))
            }
        } else {
            Array(rows) {
                Array(cols) { c ->
                    val v = nativeVoltages.getOrElse(c) { 14.0 }
                    interpolate(v, xs, ys).coerceAtLeast(0.0)
                }
            }
        }
        return Map3d(targetMap.xAxis.copyOf(), targetMap.yAxis.copyOf(), outZ)
    }

    /**
     * Estimate idle effective pulse width `te_idle = idleLoadPct * krkteMsPerPct` and recommend
     * a safe `TEMIN` / `TEMINVA` floor so oversized injectors do not force a permanently rich idle.
     */
    fun computeTemin(
        idleLoadPct: Double = 20.0,
        krkteMsPerPct: Double,
        currentTeminMs: Double? = null
    ): TeminRecommendation {
        require(idleLoadPct.isFinite() && idleLoadPct > 0.0) { "Idle load must be finite and positive" }
        require(krkteMsPerPct.isFinite() && krkteMsPerPct > 0.0) { "KRKTE must be finite and positive" }
        val idleTe = idleLoadPct * krkteMsPerPct
        val safeTarget = (idleTe * 0.60).coerceIn(0.08, 0.80)
        val recommended = if (currentTeminMs != null && currentTeminMs.isFinite() && currentTeminMs > 0.0) {
            min(currentTeminMs, safeTarget)
        } else {
            safeTarget
        }
        val warning = when {
            currentTeminMs != null && currentTeminMs.isFinite() && currentTeminMs >= idleTe * 0.90 ->
                String.format(
                    java.util.Locale.ROOT,
                    "Current TEMIN (%.3f ms) is at or above estimated idle te (%.3f ms at %.0f%% load) — idle will run rich and peg trims negative. Lower TEMIN to ≤ %.3f ms.",
                    currentTeminMs, idleTe, idleLoadPct, recommended
                )
            currentTeminMs != null && currentTeminMs.isFinite() && currentTeminMs >= idleTe * 0.75 ->
                String.format(
                    java.util.Locale.ROOT,
                    "Current TEMIN (%.3f ms) leaves minimal margin below estimated idle te (%.3f ms) — consider lowering to %.3f ms.",
                    currentTeminMs, idleTe, recommended
                )
            else -> null
        }
        return TeminRecommendation(
            idleLoadPct = idleLoadPct,
            krkteMsPerPct = krkteMsPerPct,
            estimatedIdleTeMs = idleTe,
            currentTeminMs = currentTeminMs,
            recommendedTeminMs = recommended,
            warning = warning
        )
    }

    /**
     * Linear interpolation with clamped extrapolation.
     */
    private fun interpolate(x: Double, xs: DoubleArray, ys: DoubleArray): Double {
        require(xs.size == ys.size && xs.isNotEmpty()) { "Arrays must be non-empty and same size" }

        if (x <= xs.first()) return ys.first()
        if (x >= xs.last()) return ys.last()

        var lo = 0
        var hi = xs.size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (xs[mid] <= x) lo = mid else hi = mid
        }

        val t = (x - xs[lo]) / (xs[hi] - xs[lo])
        return ys[lo] + t * (ys[hi] - ys[lo])
    }
}
