package domain.model.axisrescaler

import domain.math.map.Map3d
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import kotlin.math.abs
import kotlin.math.max

/** A typed or pasted map is copied with no fewer decimals than this, whatever its own values have. */
private const val LEAST_DECIMALS_WITHOUT_DEFINITION = 2

private const val MOST_DECIMALS = 10

/** A given breakpoint is copied to this many digits: all that were typed, without a float's noise behind them. */
private val GIVEN_DIGITS = MathContext(15, RoundingMode.HALF_UP)

/**
 * The text Copy puts on the clipboard: tab separated, the X axis first, then each row behind its Y breakpoint.
 *
 * Each part has the precision of the map it came from: the definition's decimals for a map of the car, more where
 * a value of the file needs them to read back. A breakpoint that was typed, or is the source's own, is copied whole;
 * one spread evenly between two of those has the axis's precision.
 */
fun rescalerCopyText(state: Rescaler, result: Map3d): String {
    val source = state.source.map
    val definition = (state.source as? RescalerSource.FromCar)?.definition
    fun precision(values: List<Double>, declared: Int?): Int =
        max(declared ?: LEAST_DECIMALS_WITHOUT_DEFINITION, values.maxOfOrNull { decimalsOf(it) ?: 0 } ?: 0)

    val x = precision(source.xAxis.toList(), definition?.xAxis?.decimalPl)
    val y = precision(source.yAxis.toList(), definition?.yAxis?.decimalPl)
    val z = precision(source.zAxis.flatMap { it.toList() }, definition?.zAxis?.decimalPl)

    val givenX = (state.newX.values ?: source.xAxis.toList()).toSet()
    val givenY = (state.newY.values ?: source.yAxis.toList()).toSet()

    fun breakpoint(value: Double, given: Set<Double>, decimals: Int): String =
        if (value in given && value.isFinite()) {
            BigDecimal.valueOf(value).round(GIVEN_DIGITS).stripTrailingZeros().toPlainString()
        } else {
            written(value, decimals)
        }

    return buildString {
        append('\t')
        append(result.xAxis.joinToString("\t") { breakpoint(it, givenX, x) })
        for (row in result.zAxis.indices) {
            append('\n')
            result.yAxis.getOrNull(row)?.let { append(breakpoint(it, givenY, y)) }
            for (value in result.zAxis[row]) {
                append('\t')
                append(written(value, z))
            }
        }
    }
}

/** How many decimals [value] takes to read back, or null when it takes more than any map has. */
private fun decimalsOf(value: Double): Int? {
    if (!value.isFinite()) return null
    val exact = BigDecimal.valueOf(value)
    val close = 1e-9 * max(1.0, abs(value))
    return (0..MOST_DECIMALS).firstOrNull { abs(exact.setScale(it, RoundingMode.HALF_UP).toDouble() - value) <= close }
}

private fun written(value: Double, decimals: Int): String {
    if (!value.isFinite()) return value.toString()
    val rounded = BigDecimal.valueOf(value).setScale(decimals, RoundingMode.HALF_UP)
    return if (rounded.signum() == 0) "0" else rounded.stripTrailingZeros().toPlainString()
}
