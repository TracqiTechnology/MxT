package domain.model.kfmirl

import domain.math.map.Map3d

/**
 * ECU-style inverse of KFMIOP, used to compute KFMIRL.
 *
 * The Funktionsrahmen (MED17.1.62, lines 1847119-1847120) requires: "Die Kennfelder
 * KFMIRL bzw. KFMIRLS ... sind invers zum Kennfeld KFMIOP bzw. KFMIOPS zu bedaten."
 * Stock Bosch data (ME7 551M and MED17 404E) shows the inverse is:
 *
 * 1. LINEAR per torque segment (stock 551M KFMIRL matches the linear inverse of
 *    KFMIOP to +-0.01 % load in range; the previous Fritsch-Carlson cubic in
 *    [domain.math.Inverse] deviated up to 1.6 points).
 * 2. Rows paired by RPM VALUE, interpolating KFMIOP between bracketing rpm rows
 *    (the old code paired rows by index, mis-pairing 551M KFMIRL's 7000 rpm row
 *    with KFMIOP's 6520 row, +5..16 points of error).
 * 3. The 0 % torque column keeps the base KFMIRL value (empirically bedated).
 * 4. Wherever KFMIOP carries no information — torque breakpoints above the row's
 *    max KFMIOP torque, and KFMIRL rpm rows outside KFMIOP's rpm span — the base
 *    KFMIRL cell is preserved. Stock data contradicts both flat-hold and
 *    extrapolation: 551M holds 190.99 (not the 191.25 load-axis top) with
 *    hand-shaped ramp cells (190.99 is NOT the load-axis top: raw 8149 vs the
 *    axis-top raw 8160 = 191.25), and 404E rises to 409.4 % load at
 *    (750 rpm, 100 %) past KFMIOP's 260 % top. These cells feed MDRLMX (max
 *    filling) and must not be clobbered.
 * 5. Tuned-KFMIOP guard: a preserved cell is floored at the row's running max of
 *    the computed cells, so each row stays monotonic non-decreasing in torque
 *    and KFMIRL never caps requested load below the tuned KFMIOP's top load
 *    (MDRLMX, FR 1847936/1846455). On stock data every preserved cell already
 *    exceeds the in-range values, so this is a no-op there.
 *
 * The KFMIRL screen and the Optimizer's KFMIRL suggestion (#171) both use this inverse;
 * [domain.math.Inverse] has no production caller left.
 */
object KfmirlInverse {

    /** Max encodable KFMIRL load: 0xFFFF * 0.0234375. */
    const val MAX_LOAD = 1535.98

    fun calculate(kfmiop: Map3d, kfmirlBase: Map3d): Map3d {
        val result = Map3d(kfmirlBase)

        if (kfmiop.yAxis.isEmpty() || kfmiop.xAxis.isEmpty() || kfmiop.zAxis.isEmpty()) {
            return result
        }

        for (r in result.zAxis.indices) {
            if (r >= kfmirlBase.yAxis.size) break
            val rpm = kfmirlBase.yAxis[r]

            // Rule: rows outside KFMIOP's rpm span keep the base KFMIRL row.
            if (rpm < kfmiop.yAxis.first() || rpm > kfmiop.yAxis.last()) continue

            val torqueRow = torqueRowAt(kfmiop, rpm) ?: continue
            if (torqueRow.size != kfmiop.xAxis.size || torqueRow.size < 2) continue

            val rowMaxTorque = torqueRow.max()

            // Column 0 (0 % torque) keeps the base value; start at 1.
            var computedMax = Double.NEGATIVE_INFINITY
            for (j in 1 until result.zAxis[r].size) {
                if (j >= kfmirlBase.xAxis.size) break
                val t = kfmirlBase.xAxis[j]
                if (t > rowMaxTorque) {
                    // Rule: torque above the row's KFMIOP max keeps the base cell,
                    // floored at the computed running max (tuned-KFMIOP guard).
                    if (computedMax > result.zAxis[r][j]) {
                        result.zAxis[r][j] = computedMax
                    }
                    continue
                }
                val load = invertLinear(torqueRow, kfmiop.xAxis, t) ?: continue
                val bounded = load.coerceIn(0.0, MAX_LOAD)
                result.zAxis[r][j] = bounded
                if (bounded > computedMax) computedMax = bounded
            }
        }
        return result
    }

    /** KFMIOP torque row at the given rpm, linearly interpolated between bracketing rows. */
    private fun torqueRowAt(kfmiop: Map3d, rpm: Double): Array<Double>? {
        val ys = kfmiop.yAxis
        var i = 0
        while (i < ys.size && ys[i] < rpm) i++
        if (i < ys.size && ys[i] == rpm) {
            return kfmiop.zAxis.getOrNull(i)
        }
        val lo = i - 1
        val hi = i
        if (lo < 0 || hi >= ys.size) return null
        val rowLo = kfmiop.zAxis.getOrNull(lo) ?: return null
        val rowHi = kfmiop.zAxis.getOrNull(hi) ?: return null
        if (rowLo.size != rowHi.size) return null
        val denom = ys[hi] - ys[lo]
        if (denom == 0.0) return rowLo
        val f = (rpm - ys[lo]) / denom
        return Array(rowLo.size) { rowLo[it] + (rowHi[it] - rowLo[it]) * f }
    }

    /**
     * Linear inverse: find load x such that torque(x) == t, walking the
     * (torque, load) pairs directly. First bracketing interval wins; zero-width
     * segments are skipped; values below the first point clamp to the first load.
     * Tolerates non-monotone user-edited rows without throwing.
     */
    private fun invertLinear(torque: Array<Double>, load: Array<Double>, t: Double): Double? {
        if (torque.isEmpty() || load.isEmpty()) return null
        if (t <= torque.first()) return load.first()
        val n = minOf(torque.size, load.size)
        for (k in 0 until n - 1) {
            val t0 = torque[k]
            val t1 = torque[k + 1]
            if (t0 == t1) continue
            val lo = minOf(t0, t1)
            val hi = maxOf(t0, t1)
            if (t in lo..hi) {
                return load[k] + (t - t0) / (t1 - t0) * (load[k + 1] - load[k])
            }
        }
        return null
    }
}
