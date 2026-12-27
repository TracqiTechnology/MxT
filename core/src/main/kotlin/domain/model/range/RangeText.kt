package domain.model.range

import java.math.BigDecimal
import java.math.RoundingMode

/** How Range writes a number: at most [places] decimals, no trailing zeros. */
object RangeText {
    fun number(value: Double, places: Int = 2): String {
        if (!value.isFinite()) return value.toString()
        val rounded = BigDecimal.valueOf(value).setScale(places, RoundingMode.HALF_UP)
        return if (rounded.signum() == 0) "0" else rounded.stripTrailingZeros().toPlainString()
    }
}
