package domain.model.pedal

import domain.model.CalibrationDefaults
import domain.math.map.Map3d
import kotlin.math.pow

/**
 * The knobs of the Pedal tab, on one curve of a pedal map over the pedal axis. The line is the pedal position from
 * which the curve asks for boost: where it reaches [need][crossing].
 */
object PedalShape {

    /** The pedal position where [values] first reaches [need], between the breakpoints; null where it never does. */
    fun crossing(pedal: DoubleArray, values: DoubleArray, need: Double?): Double? {
        if (need == null) return null
        val row = firstAsking(values, need) ?: return null
        if (row == 0) return pedal[0]
        val below = values[row - 1]
        return pedal[row - 1] + (need - below) / (values[row] - below) * (pedal[row] - pedal[row - 1])
    }

    /** The first pedal row that asks for boost, the one the table marks. */
    fun firstAsking(values: DoubleArray, need: Double?): Int? =
        need?.let { limit -> values.indexOfFirst { it >= limit - 1e-9 }.takeIf { it >= 0 } }

    /** Whether a line at [line] can be moved to [target]: both lie between the two ends of the pedal. */
    fun canMove(pedal: DoubleArray, line: Double, target: Double): Boolean = inside(pedal, line) && inside(pedal, target)

    private fun inside(pedal: DoubleArray, position: Double) = position > pedal.first() && position < pedal.last()

    /**
     * [values] read at warped pedal positions, so that both ends stay: the part below [line] is stretched to end at
     * [target] and the part above it to fit the rest. [response] bends the part below the line; above 0 more of its
     * torque comes in early. Without a line the whole curve is bent.
     */
    fun warp(pedal: DoubleArray, values: DoubleArray, line: Double?, target: Double?, response: Double): DoubleArray {
        val first = pedal.first()
        val last = pedal.last()
        val from = line?.takeIf { inside(pedal, it) }
        // A line at an end of the pedal leaves no part below or above it to stretch.
        if (line != null && from == null) return values.copyOf()
        val to = from?.let { target?.takeIf { inside(pedal, it) } ?: it }
        if (to == from && response == 0.0) return values.copyOf()
        val knee = from ?: last
        val moved = to ?: last
        val power = power(response)
        return DoubleArray(pedal.size) { i ->
            val position = pedal[i]
            var read = if (position <= moved) first + (position - first) * (knee - first) / (moved - first)
            else knee + (position - moved) * (last - knee) / (last - moved)
            if (read > first && read < knee && power != 1.0) {
                read = first + (knee - first) * ((read - first) / (knee - first)).pow(power)
            }
            linear(pedal, values, read)
        }
    }

    /** The exponent [response] bends the part below the line with: 0 is 1, the whole range a half to two. */
    fun power(response: Double): Double {
        if (response == 0.0) return 1.0
        val share = response.coerceIn(-CalibrationDefaults.PEDAL_RESPONSE_RANGE, CalibrationDefaults.PEDAL_RESPONSE_RANGE) /
            CalibrationDefaults.PEDAL_RESPONSE_RANGE
        return if (share > 0) CalibrationDefaults.PEDAL_RESPONSE_MIN_POWER.pow(share)
        else CalibrationDefaults.PEDAL_RESPONSE_MAX_POWER.pow(-share)
    }

    /**
     * The part of [values] above [need] stretched so that the last pedal position holds [top]. A curve that never
     * asks for boost, and one asked for a top at or under [need], stays.
     */
    fun stretchTop(values: DoubleArray, need: Double?, top: Double): DoubleArray {
        val old = values.last()
        if (need == null || old <= need || top <= need || top == old) return values.copyOf()
        return DoubleArray(values.size) { i ->
            val value = values[i]
            if (value <= need) value else need + (value - need) * (top - need) / (old - need)
        }
    }

    private fun linear(x: DoubleArray, y: DoubleArray, at: Double): Double {
        var i = 0
        while (i < x.size - 2 && at > x[i + 1]) i++
        val share = ((at - x[i]) / (x[i + 1] - x[i])).coerceIn(0.0, 1.0)
        return y[i] + (y[i + 1] - y[i]) * share
    }
}

/**
 * [map] with the knobs on it. [need] is the value at which a speed asks for boost, [target] the pedal position its
 * line is to stand at. Speeds below [CalibrationDefaults.PEDAL_KNOBS_FROM_RPM] stay: they are creep and pulling away.
 */
fun shapePedalMap(
    map: Map3d,
    need: (Double) -> Double?,
    target: (rpm: Double, line: Double) -> Double?,
    response: Double,
    fullPedal: Double? = null,
): Map3d {
    val grid = PedalGrid(map)
    if (grid.pedal.size < 2) return Map3d(map)
    val curves = Array(grid.rpm.size) { r ->
        val curve = grid.curve(r)
        val speed = grid.rpm[r]
        if (speed < CalibrationDefaults.PEDAL_KNOBS_FROM_RPM) return@Array curve
        val limit = need(speed)
        val line = PedalShape.crossing(grid.pedal, curve, limit)
        val warped = PedalShape.warp(grid.pedal, curve, line, line?.let { target(speed, it) }, response)
        if (fullPedal == null || line == null) warped else PedalShape.stretchTop(warped, limit, fullPedal)
    }
    return grid.replaced { r, p -> curves[r][p] }
}
