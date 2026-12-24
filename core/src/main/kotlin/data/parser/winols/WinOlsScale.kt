package data.parser.winols

import kotlin.math.abs

/**
 * The factor Bosch gave a map, where a definition has only its first six decimals.
 *
 * A KP file and its CSV export hold most factors rounded to six decimals. That costs 0.023438 nothing, but it leaves
 * the small ones with a digit or two: KFPBRK's 1/32768 is 0.000031 there, 1.6 % high, and KFURL's 0.3/65536 is
 * 0.000005, 9 % high. 1/16384, 1/32768 and 1/65536 are what 0.000061, 0.000031 and 0.000015 stand for in the 551M.
 * KFURL's half, for a 5120 hPa sensor, is 0.000003 (31 % high) or 0.0000025. The 551M XDFs round KFURL the same way.
 * Any other factor is taken as written.
 */
object WinOlsScale {
    private val kfurl = listOf(0.000005 to 0.3 / 65536, 0.000003 to 0.15 / 65536, 0.0000025 to 0.15 / 65536)
    private val exact = listOf(0.000061 to 1.0 / 16384, 0.000031 to 1.0 / 32768, 0.000015 to 1.0 / 65536)

    /** The exact factor of [map] (blank for an axis), which WinOLS has as [factor]. */
    fun exact(map: String, factor: Double): Double {
        val known = if (isKfurl(map)) kfurl else exact
        return known.firstOrNull { (rounded, _) -> abs(rounded - factor) < 1e-12 }?.second ?: factor
    }

    fun isKfurl(map: String): Boolean = map.substringBefore(' ') == "KFURL"
}
