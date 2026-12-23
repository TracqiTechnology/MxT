package domain.math

import java.util.Collections
import kotlin.math.abs

object Index {

    fun proportion(a: Double, b: Double, x: Double): Double {
        if (a == b) return 0.0
        require(a <= b) { "b must be greater than a! -> b: $b a: $a" }
        return (x - a) / (b - a)
    }

    fun getInsertIndex(values: List<Double>, value: Double): Int {
        if (values.isEmpty()) return -1
        if (values.size == 1) return 0
        if (!value.isFinite() || !isSorted(values)) {
            return linearScanNearest(values, value)
        }

        var index = Collections.binarySearch(values, value)
        if (index < 0) {
            index = abs(index + 1)
        }
        index = minOf(index, values.size - 1)

        if (index > 0) {
            val a = values[index - 1]
            val b = values[index]
            val p = proportion(a, b, value)
            if (p < 0.50) {
                index--
            }
        }

        return index
    }

    /**
     * The indices whose breakpoint equals the one at [index]. Staged tunes end an axis by repeating its last
     * breakpoint; the ECU reads the first of the equal columns below it and the last one above it, so they are one bin.
     */
    fun equalBreakpoints(axis: Array<Double>, index: Int): IntRange {
        var first = index
        var last = index
        while (first > 0 && axis[first - 1] == axis[index]) first--
        while (last < axis.lastIndex && axis[last + 1] == axis[index]) last++
        return first..last
    }

    private fun isSorted(values: List<Double>): Boolean {
        if (values.any { !it.isFinite() }) return false
        for (i in 1 until values.size) {
            if (values[i] < values[i - 1]) return false
        }
        return true
    }

    private fun linearScanNearest(values: List<Double>, value: Double): Int {
        if (values.isEmpty()) return -1
        var nearestIndex = 0
        var nearestDistance = abs(values[0] - value).let { if (it.isNaN()) Double.POSITIVE_INFINITY else it }
        for (i in 1 until values.size) {
            val distance = abs(values[i] - value)
            if (!distance.isNaN() && distance < nearestDistance) {
                nearestDistance = distance
                nearestIndex = i
            }
        }
        return nearestIndex
    }
}
