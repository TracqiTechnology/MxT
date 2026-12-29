package domain.model.ldrpid

import data.parser.xdf.AxisDefinition
import domain.model.me7.Hack5120Mode

/**
 * Floors an upper-limited engineering [value] to the highest count storable by [storedValue] that does not exceed
 * [value].
 *
 * When a writer rounds to the nearest count rather than truncating, a value whose fractional count sits in the upper
 * half of a quantization step would round up past its upper limit. Stepping down by the axis slope lands on the
 * lower adjacent count without changing [data.writer.BinWriter].
 */
object StorableFloor {
    private const val EPS = 1e-12

    fun floor(
        axis: AxisDefinition,
        value: Double,
        storedValue: (AxisDefinition, Double) -> Double,
        step: Double? = Hack5120Mode.linearSlope(axis),
    ): Double {
        if (!value.isFinite()) return value
        val stored = storedValue(axis, value)
        if (!stored.isFinite() || stored <= value + EPS) return stored
        val s = step?.takeIf { it.isFinite() && it > 0.0 } ?: return stored
        var previous = stored
        for (k in 1..8) {
            val candidate = storedValue(axis, stored - s * k)
            if (!candidate.isFinite()) return previous
            if (candidate <= value + EPS) return candidate
            if (candidate >= previous - EPS) return candidate
            previous = candidate
        }
        return previous
    }
}
