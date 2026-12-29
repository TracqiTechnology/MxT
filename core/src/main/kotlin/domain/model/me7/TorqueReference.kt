package domain.model.me7

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.kfmiop.Kfmiop
import java.util.Locale
import kotlin.math.abs

/**
 * MDNORM, the Nm of 100 % torque, and the maps that hold a torque in % of it, when KFMIOP goes onto another torque scale:
 * all keep the Nm they stood for. Those maps are KFMDS (drag), KFMRES and KFMRESK (idle reserve) and KFDMDARO and KFDMDADP
 * (how much the anti-jerk control may add). [factor] is the new percentage of a torque over the old one.
 */
class TorqueReference private constructor(
    val factor: Double, val mdnorm: Mdnorm?, private val inPercent: List<Pair<TableDefinition, Map3d>>,
    private val stored: (AxisDefinition, Double) -> Double
) {
    /** [wanted] is what the new scale asks for, [after] what the BIN and CAN can hold of it. */
    data class Mdnorm(val definition: TableDefinition, val before: Double, val after: Double, val wanted: Double)

    /** Every table definition included in this torque-reference write (scaled maps plus MDNORM if present). */
    val definitions: List<TableDefinition>
        get() = inPercent.map { it.first } + listOfNotNull(mdnorm?.definition)

    /**
     * [batch], the write of KFMIOP, with all of them in it. KFMDS stands on KFMIOP's axes: a write that moves them has it resampled
     * already, and one that leaves them, or moves them by less than a count, does not have it.
     */
    fun addTo(batch: List<Pair<TableDefinition, Map3d>>): List<Pair<TableDefinition, Map3d>> {
        fun scales(definition: TableDefinition) = inPercent.any { it.first.zAxis.address == definition.zAxis.address }
        val written = batch.mapTo(HashSet()) { it.first.zAxis.address }
        return batch.map { (definition, map) -> definition to if (scales(definition)) Map3d(map.xAxis, map.yAxis, scaled(definition, map)) else map } +
            inPercent.filter { it.first.zAxis.address !in written }.map { (definition, map) -> definition to Map3d(emptyArray(), emptyArray(), scaled(definition, map)) } +
            listOfNotNull(mdnorm?.let { it.definition to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(it.after))) })
    }

    /** What goes with KFMIOP, and what the tuner has to see to because the definition lacks it. */
    override fun toString(): String {
        val scale = "%.3f".format(Locale.ROOT, factor)
        val present = IN_PERCENT.filter { name -> inPercent.any { (definition, _) -> isNamed(definition, name) } }
        fun scaled(names: List<String>) = if (names.isEmpty()) null else and(names) + " × $scale"
        val written = listOfNotNull(
            scaled(present),
            mdnorm?.let {
                "MDNORM ${nm(it.before)} → ${nm(it.after)} Nm" + if (it.wanted > MDNORM_MAX) " (CAN carries no more; the scale asks for ${nm(it.wanted)})" else ""
            }
        )
        val missing = listOfNotNull(scaled(IN_PERCENT - present.toSet()), if (mdnorm == null) "MDNORM ÷ $scale" else null)
        return listOf("Written with it: " to written, "Not in this definition: " to missing).filter { it.second.isNotEmpty() }
            .joinToString(" ") { (what, maps) -> what + maps.joinToString() + "." }
    }

    private fun nm(value: Double) = "%.0f".format(Locale.ROOT, value)

    private fun and(names: List<String>) = if (names.size == 1) names.single() else names.dropLast(1).joinToString() + " and " + names.last()

    private fun scaled(definition: TableDefinition, map: Map3d) =
        Array(map.zAxis.size) { r -> Array(map.zAxis[r].size) { c -> nearest(stored, definition.zAxis, map.zAxis[r][c] * factor) } }

    companion object {
        /** The ECU sends MDNORM in six bits, of 10 Nm each and of 20 Nm above 630. */
        const val MDNORM_MAX = 1270.0

        private val IN_PERCENT = listOf("KFMDS", "KFMRES", "KFMRESK", "KFDMDARO", "KFDMDADP")

        private fun isNamed(definition: TableDefinition, name: String) = definition.tableName.trim().let { it == name || it.startsWith("$name (") }

        /** The count nearest to [value]: past the middle of two, the same distance again reaches the next one. */
        private fun nearest(stored: (AxisDefinition, Double) -> Double, axis: AxisDefinition, value: Double): Double =
            stored(axis, 2 * value - stored(axis, value))

        /** Reading the scale back from a file that was just rescaled is off by up to a count of the 8-bit maps. */
        private const val SAME_SCALE = 0.01

        /** Null when [kfmiop] stays on its torque scale. [stored] is what a cell keeps of a value: the writer cuts to a whole count. */
        fun of(kfmiop: Kfmiop, tables: List<Pair<TableDefinition, Map3d>>, stored: (AxisDefinition, Double) -> Double): TorqueReference? {
            val factor = kfmiop.torqueScale
            if (!factor.isFinite() || factor <= 0.0 || abs(factor - 1) <= SAME_SCALE) return null
            fun named(name: String) = tables.filter { (definition, _) ->
                isNamed(definition, name) && !definition.kpAddressNote
            }.distinctBy { it.first.zAxis.address }
            val mdnorm = named("MDNORM").firstOrNull()?.let { (definition, map) ->
                val before = map.zAxis.singleOrNull()?.singleOrNull()?.takeIf { it > 0.0 } ?: return@let null
                val wanted = before / factor
                val target = wanted.coerceAtMost(maxOf(before, MDNORM_MAX))
                Mdnorm(definition, before, nearest(stored, definition.zAxis, target), wanted)
            }
            return TorqueReference(factor, mdnorm, IN_PERCENT.flatMap { named(it) }, stored)
        }
    }
}
