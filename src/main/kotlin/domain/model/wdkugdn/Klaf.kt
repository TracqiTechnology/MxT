package domain.model.wdkugdn

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import java.util.Locale
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * KLAF, the ECU's normalised outflow curve over pspvdk (FR me7-raw.txt l.52932-52935: 1 below 0.528), read at
 * [Wdkugdn.PSPVDKUG]. A definition file that holds the curve supplies it; otherwise the isentropic curve of air stands in.
 */
object Klaf {
    /** Where the value at 0.95 came from, for the screen. */
    class Use(val value: Double, val source: String) {
        val text: String
            get() = "$source (0.95 → ${String.format(Locale.ROOT, "%.4f", value)})"
    }

    sealed interface Resolution {
        class Defined(val use: Use) : Resolution
        data object Absent : Resolution
        class Refused(val reason: String) : Resolution
    }

    const val KAPPA = 1.4

    /**
     * The isentropic mass flux of air through a nozzle over the pressure ratio [r] = p_downstream / p_upstream, divided by
     * its choked value: 1 up to the critical ratio (2 / (kappa + 1))^(kappa / (kappa - 1)) = 0.52828, falling to 0 at r = 1.
     */
    fun isentropic(r: Double, kappa: Double = KAPPA): Double {
        val critical = (2.0 / (kappa + 1.0)).pow(kappa / (kappa - 1.0))
        fun flow(x: Double) = sqrt(2.0 * kappa / (kappa - 1.0) * (x.pow(2.0 / kappa) - x.pow((kappa + 1.0) / kappa)))
        return if (r <= critical) 1.0 else flow(r) / flow(critical)
    }

    fun isNamedKlaf(name: String): Boolean = WdkugdnInputs.isNamed(name, "KLAF")

    /** The curve of the loaded definitions at 0.95, or [Resolution.Absent] when they hold none. */
    fun resolve(mapList: List<Pair<TableDefinition, Map3d>>): Resolution {
        val found = mapList.filter { isNamedKlaf(it.first.tableName) }
        if (found.isEmpty()) return Resolution.Absent
        if (found.size > 1) {
            return Resolution.Refused("The definitions hold KLAF ${found.size} times (${found.joinToString(", ") { it.first.toString().replace(Regex("\\s+"), " ") }}): MxT will not guess which one.")
        }
        val (def, map) = found.single()
        val (axis, values) = curve(map) ?: return Resolution.Refused("${def.tableName} is not a curve (one row or one column of values).")
        if (axis.size < 2 || axis.any { !it.isFinite() } || values.any { !it.isFinite() } ||
            (1 until axis.size).any { axis[it] <= axis[it - 1] }
        ) return Resolution.Refused("${def.tableName}'s pressure-ratio axis is not a usable, increasing axis.")
        val at = Wdkugdn.PSPVDKUG
        if (axis.first() > at || axis.last() < at) {
            return Resolution.Refused("${def.tableName}'s axis runs ${axis.first()} to ${axis.last()} and does not reach pspvdk 0.95.")
        }
        val value = Map3d(axis.toTypedArray(), arrayOf(0.0), arrayOf(values.toTypedArray())).lookup(at, 0.0)
        if (!(value > 0.0 && value <= 1.0)) {
            return Resolution.Refused("${def.tableName} at pspvdk 0.95 is $value: a normalised outflow curve lies in (0, 1].")
        }
        return Resolution.Defined(Use(value, "KLAF from ${def.tableName}"))
    }

    /** The isentropic stand-in, named as such on the screen. */
    fun isentropicUse(): Use = Use(
        isentropic(Wdkugdn.PSPVDKUG), "KLAF: isentropic κ=$KAPPA (no KLAF in the definition file)"
    )

    private fun curve(map: Map3d): Pair<List<Double>, List<Double>>? = when {
        map.zAxis.size == 1 && map.zAxis[0].size == map.xAxis.size -> map.xAxis.toList() to map.zAxis[0].toList()
        map.zAxis.isNotEmpty() && map.zAxis.all { it.size == 1 } && map.zAxis.size == map.yAxis.size ->
            map.yAxis.toList() to map.zAxis.map { it[0] }
        else -> null
    }
}
