package domain.math.map

import kotlin.math.abs

/**
 * A map copied out of the Axis Rescaler (or TunerPro) carries two decimals: breakpoint 19.9921875 arrives as 19.99.
 * Written back as typed, 19.99 / 0.0234375 = 852.9 is not the stored count 853, so every untouched breakpoint
 * (and any other value that has no exact two-decimal form) would move by a count in the BIN.
 *
 * Snaps each pasted breakpoint to the [reference] breakpoint it can only be a rounded copy of (within half a unit of the
 * last copied decimal), and each pasted value to the [reference] value at the same pair of breakpoints under the same rule.
 * Anything further away is a new number and stays as pasted.
 */
fun Map3d.snappedTo(reference: Map3d, tolerance: Double = COPY_PRECISION): Map3d {
    fun snapAxis(pasted: Array<Double>, known: Array<Double>): Array<Double> =
        Array(pasted.size) { i ->
            known.firstOrNull { abs(it - pasted[i]) <= tolerance } ?: pasted[i]
        }

    val x = snapAxis(xAxis, reference.xAxis)
    val y = snapAxis(yAxis, reference.yAxis)
    val z = Array(zAxis.size) { r ->
        Array(zAxis[r].size) { c ->
            val refRow = reference.yAxis.indexOf(y[r])
            val refCol = reference.xAxis.indexOf(x[c])
            val known = reference.zAxis.getOrNull(refRow)?.getOrNull(refCol)
            if (known != null && abs(known - zAxis[r][c]) <= tolerance) known else zAxis[r][c]
        }
    }
    return Map3d(x, y, z)
}

/** Half of the last decimal of the two-decimal copy, plus floating-point slack. */
const val COPY_PRECISION = 0.005 + 1e-9
