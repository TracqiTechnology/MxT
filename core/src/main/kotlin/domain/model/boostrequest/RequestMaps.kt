package domain.model.boostrequest

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import java.util.Locale
import kotlin.math.abs

/** One map a write changes, in the file's own layout. */
typealias MapWrite = Pair<TableDefinition, Map3d>

/** How the file stores a value: the writer's own range and rounding, so a proposal shows what a write would leave. */
class ValueStorage(
    val range: (AxisDefinition) -> ClosedFloatingPointRange<Double>?,
    val stored: (AxisDefinition, Double) -> Double,
    val decodeRaw: (AxisDefinition, Long) -> Double,
)

/** A map the page asks for: found, not in the definition, or in it in a way that cannot be written safely. */
sealed interface Resolved<out T> {
    data class Found<T>(val value: T) : Resolved<T>
    data object Absent : Resolved<Nothing>
    data class Unusable(val reason: String) : Resolved<Nothing>
}

fun <T> Resolved<T>.valueOrNull(): T? = (this as? Resolved.Found)?.value

/** A curve over engine speed, stored as one row or one column. */
class RpmCurve(val definition: TableDefinition, val native: Map3d, val rpm: List<Double>, val values: List<Double>) {
    private val inColumns: Boolean = native.zAxis.size == 1 && native.zAxis[0].size == rpm.size

    /** The file's map with [updated] in place of its values; the axes stay. */
    fun withValues(updated: List<Double>): Map3d {
        require(updated.size == rpm.size)
        val z = Array(native.zAxis.size) { r ->
            Array(native.zAxis[r].size) { c -> updated[if (inColumns) c else r] }
        }
        return Map3d(native.xAxis, native.yAxis, z)
    }

    /** What identifies this curve: the file's bytes it was read from and what they held. */
    val identity: String get() = identityOf(definition, native)
}

internal fun identityOf(definition: TableDefinition, map: Map3d): String = buildString {
    append(definition.tableName).append('@').append(definition.zAxis.address).append(':')
    append(map.xAxis.joinToString(",")).append('|').append(map.yAxis.joinToString(",")).append('|')
    append(map.zAxis.joinToString(";") { it.joinToString(",") })
}

/** Linear interpolation over an ascending axis, held at its ends. */
internal fun interpolate(axis: List<Double>, values: List<Double>, at: Double): Double {
    if (axis.isEmpty()) return Double.NaN
    if (at <= axis.first()) return values.first()
    if (at >= axis.last()) return values.last()
    val hi = axis.indexOfFirst { it >= at }
    val lo = hi - 1
    val fraction = (at - axis[lo]) / (axis[hi] - axis[lo])
    return values[lo] + (values[hi] - values[lo]) * fraction
}

internal fun differs(a: Double, b: Double): Boolean = abs(a - b) > 1e-9

internal fun isAscending(axis: List<Double>): Boolean =
    axis.all { it.isFinite() } && axis.zipWithNext().all { (a, b) -> b > a }

/** A codeword, a RAM pointer or a view of another map's axis: never a calibration map of its own. */
internal fun isAxisOrPointerView(definition: TableDefinition): Boolean {
    val name = definition.tableName.trim().lowercase(Locale.ROOT)
    val description = definition.tableDescription.trim().lowercase(Locale.ROOT)
    return name.contains("code word") || name.contains("codeword") || name.startsWith("cw") ||
        description == "x axis" || description == "y axis" ||
        name.startsWith("axis:") || name.endsWith(" axis") ||
        name.contains(" addr") || name.contains(" x nmot") || name.contains(" y nmot")
}

private val PRESSURE_TOKEN = Regex("""(?<![a-z])(psi|m?bar)(?![a-z])""", RegexOption.IGNORE_CASE)

/** One pressure over another, "bar/bar": a ratio, not a pressure. */
private val RATIO_UNIT = Regex("""(psi|m?bar|hpa)(_?abs)?\s*/\s*(psi|m?bar|hpa)(_?abs)?""", RegexOption.IGNORE_CASE)

/** The same bytes shown in pressure units: never the map the page writes. */
internal fun isPressureView(definition: TableDefinition): Boolean {
    val unit = definition.zAxis.unit.replace(RATIO_UNIT, "")
    return PRESSURE_TOKEN.containsMatchIn("${definition.tableName} $unit") ||
        Regex("""\((psi|m?bar)\)""", RegexOption.IGNORE_CASE).containsMatchIn(definition.tableDescription) ||
        unit.equals("bar", ignoreCase = true)
}

/** Whether [title] names the Bosch symbol [symbol]: alone, with a suffix, in brackets or in parentheses. */
internal fun namesSymbol(title: String, symbol: String): Boolean {
    val name = title.trim().uppercase(Locale.ROOT)
    return name == symbol || name.startsWith("$symbol ") || name.startsWith("${symbol}_") ||
        name.startsWith("$symbol(") || name.startsWith("[$symbol]") || name.contains("($symbol)")
}
