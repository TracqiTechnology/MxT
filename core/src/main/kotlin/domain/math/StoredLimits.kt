package domain.math

import data.parser.bin.EquationEvaluator
import data.parser.xdf.AxisDefinition
import kotlin.math.abs

/*
 * BinWriter stores the nearest count, which can lie past a limit. A value a limit set takes one of these instead.
 * [stored] is what [axis] reads back after a value is written to it.
 */

/** The highest value [axis] holds at or below [value]. */
fun storedAtOrBelow(axis: AxisDefinition, value: Double, stored: (Double) -> Double): Double {
    val step = storageStep(axis)
    val nearest = stored(value)
    return if (step > 0.0 && nearest > value + step * 1e-6) stored(value - step * 0.5) else nearest
}

/** The lowest value [axis] holds at or above [value]. */
fun storedAtOrAbove(axis: AxisDefinition, value: Double, stored: (Double) -> Double): Double {
    val step = storageStep(axis)
    val nearest = stored(value)
    return if (step > 0.0 && nearest < value - step * 1e-6) stored(value + step * 0.5) else nearest
}

/** One count of [axis] in engineering units; 0 where it stores any value. */
private fun storageStep(axis: AxisDefinition): Double = if (axis.isFloat) 0.0 else runCatching {
    abs(
        EquationEvaluator.evaluate(1.0, axis.equation, axis.varId) -
            EquationEvaluator.evaluate(0.0, axis.equation, axis.varId)
    )
}.getOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
