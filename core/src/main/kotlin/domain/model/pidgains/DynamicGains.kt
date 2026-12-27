package domain.model.pidgains

import domain.math.map.Map3d

/**
 * Dynamic boost-controller gains from the fixed-duty sweep and the Funktionsrahmen rules.
 *
 * Citations:
 * - ME7 `me7/me7-raw.txt` 144440-144447 (`LDRQ0DY = 100 % / emax`, `% / 100 hPa`)
 * - ME7 `me7/me7-raw.txt` 144453-144455 (`KFLDRQ2 = 0` below 2500 rpm, max `0.6 * LDRQ0DY`, fade to 0 outside 100-500 hPa)
 * - ME7 `me7/me7-raw.txt` 144469-144470 (lowering allowed; raising is not allowed)
 * - MED17 `med17/Funktionsrahmen_MED17.1.62_audiR5TFSI_EA855EVOSPORT.txt` 108911-108920
 */
object DynamicGains {
    /** Matches `Me7PhysicsModel.isPidDForbiddenAtRpm` (`me7/me7-raw.txt` 144453). */
    const val D_GAIN_MIN_RPM = 2500.0
    const val D_GAIN_MAX_RATIO = 0.6
    const val D_GAIN_MIN_DEVIATION_HPA = 100.0
    const val D_GAIN_MAX_DEVIATION_HPA = 500.0

    /**
     * Mean full-load boost minus mean 0 %-duty base boost, both in hPa over ambient,
     * averaged strictly over the rpm keys present in both maps with finite values.
     * Returns null when no rpm has both values or when the resulting deviation is not positive.
     */
    fun emaxHpa(
        fullLoadOverAmbientHpa: Map<Double, Double>,
        baseOverAmbientHpa: Map<Double, Double>
    ): Double? {
        val shared = fullLoadOverAmbientHpa.keys.filter { rpm ->
            val full = fullLoadOverAmbientHpa[rpm]
            val base = baseOverAmbientHpa[rpm]
            full != null && full.isFinite() && base != null && base.isFinite()
        }
        if (shared.isEmpty()) return null
        val fullMean = shared.sumOf { fullLoadOverAmbientHpa.getValue(it) } / shared.size
        val baseMean = shared.sumOf { baseOverAmbientHpa.getValue(it) } / shared.size
        val emax = fullMean - baseMean
        return emax.takeIf { it.isFinite() && it > 0.0 }
    }

    /** Dynamic P gain in `% / 100 hPa`: `100 % / (emaxHpa / 100) = 10000 / emaxHpa`. */
    fun pGain(emaxHpa: Double): Double? =
        if (emaxHpa.isFinite() && emaxHpa > 0.0) 10_000.0 / emaxHpa else null

    /**
     * Returns a copy of [file] with every positive finite cell capped at [calculated].
     * Cells already at or below [calculated] (including zero cells) are left unchanged.
     */
    fun lowered(file: Map3d, calculated: Double): Map3d {
        require(calculated.isFinite() && calculated >= 0.0) { "calculated gain must be finite and >= 0, got $calculated" }
        val nextZ = Array(file.zAxis.size) { row ->
            val src = file.zAxis[row]
            Array(src.size) { col ->
                val current = src[col]
                if (!current.isFinite() || current <= 0.0) current else minOf(current, calculated)
            }
        }
        return Map3d(file.xAxis.clone(), file.yAxis.clone(), nextZ)
    }

    /**
     * Caps [kfldrq2] directly by the Funktionsrahmen D-gain rule:
     * - `0` below [D_GAIN_MIN_RPM]
     * - `0` where deviation is strictly below [D_GAIN_MIN_DEVIATION_HPA] or above [D_GAIN_MAX_DEVIATION_HPA]
     * - at most `[D_GAIN_MAX_RATIO] * pGainAtRpm(rpm, deviationHpa)` otherwise
     * - never above the file's existing cell value (`min(file, cap)`); cells already `<= 0` stay untouched.
     */
    fun dGainCap(
        kfldrq2: Map3d,
        pGainAtRpm: (rpm: Double, deviationHpa: Double) -> Double,
        deviationHpaPerUnit: Double = 1.0,
        rpmOnXAxis: Boolean = false
    ): Map3d {
        val nextZ = Array(kfldrq2.zAxis.size) { row ->
            val src = kfldrq2.zAxis[row]
            Array(src.size) { col ->
                val current = src[col]
                if (!current.isFinite() || current <= 0.0) return@Array current
                val rpm = if (rpmOnXAxis) kfldrq2.xAxis.getOrNull(col) else kfldrq2.yAxis.getOrNull(row)
                val rawDev = if (rpmOnXAxis) kfldrq2.yAxis.getOrNull(row) else kfldrq2.xAxis.getOrNull(col)
                if (rpm == null || rawDev == null || !rpm.isFinite() || !rawDev.isFinite()) return@Array current
                val deviationHpa = rawDev * deviationHpaPerUnit
                val cap = when {
                    rpm < D_GAIN_MIN_RPM -> 0.0
                    deviationHpa < D_GAIN_MIN_DEVIATION_HPA || deviationHpa > D_GAIN_MAX_DEVIATION_HPA -> 0.0
                    else -> {
                        val p = pGainAtRpm(rpm, deviationHpa)
                        if (!p.isFinite()) return@Array current
                        D_GAIN_MAX_RATIO * maxOf(0.0, p)
                    }
                }
                minOf(current, cap)
            }
        }
        return Map3d(kfldrq2.xAxis.clone(), kfldrq2.yAxis.clone(), nextZ)
    }

    /** Linearly interpolates a 1D gain map at [rpm] (clamped at endpoints). */
    fun interpolate1d(map: Map3d, rpm: Double, rpmOnXAxis: Boolean = map.xAxis.size >= map.yAxis.size): Double {
        val axis = if (rpmOnXAxis) map.xAxis else map.yAxis
        if (axis.isEmpty()) return 0.0
        fun valueAt(index: Int): Double =
            if (rpmOnXAxis) map.zAxis.getOrNull(0)?.getOrNull(index) ?: 0.0
            else map.zAxis.getOrNull(index)?.getOrNull(0) ?: 0.0
        if (rpm <= axis.first()) return valueAt(0)
        if (rpm >= axis.last()) return valueAt(axis.lastIndex)
        for (i in 0 until axis.lastIndex) {
            val a = axis[i]
            val b = axis[i + 1]
            if (rpm in a..b) {
                if (b == a) return valueAt(i)
                val t = (rpm - a) / (b - a)
                return valueAt(i) * (1.0 - t) + valueAt(i + 1) * t
            }
        }
        return valueAt(axis.lastIndex)
    }

    /** Bilinearly interpolates a 2D gain map at ([rpm], [deviationHpa]). */
    fun interpolate2d(
        map: Map3d,
        rpm: Double,
        deviationHpa: Double,
        deviationHpaPerUnit: Double = 1.0,
        rpmOnXAxis: Boolean = false
    ): Double {
        val xAxis = map.xAxis
        val yAxis = map.yAxis
        if (xAxis.isEmpty() || yAxis.isEmpty()) return 0.0
        val targetX = if (rpmOnXAxis) rpm else deviationHpa / deviationHpaPerUnit
        val targetY = if (rpmOnXAxis) deviationHpa / deviationHpaPerUnit else rpm
        val (xi0, xi1, tx) = bracket(xAxis, targetX)
        val (yi0, yi1, ty) = bracket(yAxis, targetY)
        val v00 = map.zAxis.getOrNull(yi0)?.getOrNull(xi0) ?: 0.0
        val v10 = map.zAxis.getOrNull(yi0)?.getOrNull(xi1) ?: 0.0
        val v01 = map.zAxis.getOrNull(yi1)?.getOrNull(xi0) ?: 0.0
        val v11 = map.zAxis.getOrNull(yi1)?.getOrNull(xi1) ?: 0.0
        val top = v00 * (1.0 - tx) + v10 * tx
        val bottom = v01 * (1.0 - tx) + v11 * tx
        return top * (1.0 - ty) + bottom * ty
    }

    private fun bracket(axis: Array<Double>, target: Double): Triple<Int, Int, Double> {
        if (target <= axis.first()) return Triple(0, 0, 0.0)
        if (target >= axis.last()) return Triple(axis.lastIndex, axis.lastIndex, 0.0)
        for (i in 0 until axis.lastIndex) {
            val a = axis[i]
            val b = axis[i + 1]
            if (target in a..b) {
                val t = if (b == a) 0.0 else (target - a) / (b - a)
                return Triple(i, i + 1, t)
            }
        }
        return Triple(axis.lastIndex, axis.lastIndex, 0.0)
    }
}
