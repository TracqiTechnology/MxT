package domain.model.sharedaxis

import domain.model.range.RangeQuantity

/**
 * How a map goes on past the old top of a stretched axis. Along load it follows the line through its last two
 * breakpoints, an ignition map no lower than [floor] (or than the line's own lowest value); along rpm, and along an
 * axis nothing says is load, the last value holds.
 */
data class PastTop(val slopeX: Boolean = false, val slopeY: Boolean = false, val floor: Double? = null) {

    /** The value at [point], past the last breakpoint of [axis], of the line that reads [values] along it. */
    fun beyond(axis: Array<Double>, values: List<Double>, point: Double): Double {
        val last = axis.lastIndex
        // A factory axis may repeat its last breakpoint: the line runs through the last two that differ.
        val before = (last - 1 downTo 0).firstOrNull { axis[it] < axis[last] } ?: return values.last()
        val slope = (values[last] - values[before]) / (axis[last] - axis[before])
        val value = values[last] + slope * (point - axis[last])
        return floor?.let { maxOf(value, minOf(it, values.min())) } ?: value
    }

    companion object {
        /** The rule for a map whose x and y axes are measured in [x] and [y]. */
        fun of(x: RangeQuantity?, y: RangeQuantity?, ignition: Boolean) = PastTop(
            slopeX = x == RangeQuantity.LOAD,
            slopeY = y == RangeQuantity.LOAD,
            floor = IGNITION_FLOOR.takeIf { ignition },
        )

        /** The last value holds. */
        val HOLD = PastTop()

        /** The lowest ignition angle an extension goes to, as `Kfzw.generateKfzw` has it. */
        const val IGNITION_FLOOR = -13.5
    }
}
