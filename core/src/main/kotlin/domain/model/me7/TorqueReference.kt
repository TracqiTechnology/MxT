package domain.model.me7

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.kfmiop.Kfmiop
import java.util.Locale
import kotlin.math.abs

/**
 * MDNORM, the Nm of 100 % torque, and KFMDS, the drag torque in %, when KFMIOP goes onto another torque scale: both keep
 * the Nm they stood for. [factor] is the new percentage of a torque over the old one.
 */
class TorqueReference private constructor(
    val factor: Double, val mdnorm: Mdnorm?, private val drag: List<Pair<TableDefinition, Map3d>>
) {
    /** [wanted] is what the new scale asks for, [after] what the BIN and CAN can hold of it. */
    data class Mdnorm(val definition: TableDefinition, val before: Double, val after: Double, val wanted: Double)

    /**
     * [batch], the write of KFMIOP, with both in it. KFMDS stands on KFMIOP's axes: a write that moves them has it resampled
     * already, and one that leaves them, or moves them by less than a count, does not have it.
     */
    fun addTo(batch: List<Pair<TableDefinition, Map3d>>): List<Pair<TableDefinition, Map3d>> {
        fun isDrag(definition: TableDefinition) = drag.any { it.first.zAxis.address == definition.zAxis.address }
        val written = batch.mapTo(HashSet()) { it.first.zAxis.address }
        return batch.map { (definition, map) -> definition to if (isDrag(definition)) scaled(map) else map } +
            drag.filter { it.first.zAxis.address !in written }.map { (definition, map) -> definition to scaled(map) } +
            listOfNotNull(mdnorm?.let { it.definition to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(it.after))) })
    }

    /** What goes with KFMIOP, and what the tuner has to see to because the definition lacks it. */
    override fun toString(): String {
        val scale = "%.3f".format(Locale.ROOT, factor)
        val written = listOfNotNull(
            if (drag.isEmpty()) null else "KFMDS × $scale",
            mdnorm?.let {
                "MDNORM ${nm(it.before)} → ${nm(it.after)} Nm" + if (it.wanted > MDNORM_MAX) " (CAN carries no more; the scale asks for ${nm(it.wanted)})" else ""
            }
        )
        val missing = listOfNotNull(if (drag.isEmpty()) "KFMDS × $scale" else null, if (mdnorm == null) "MDNORM ÷ $scale" else null)
        return listOf("Written with it: " to written, "Not in this definition: " to missing).filter { it.second.isNotEmpty() }
            .joinToString(" ") { (what, maps) -> what + maps.joinToString(" and ") + "." }
    }

    private fun nm(value: Double) = "%.0f".format(Locale.ROOT, value)

    private fun scaled(map: Map3d) = Map3d(map).apply { for (row in zAxis) for (c in row.indices) row[c] *= factor }

    companion object {
        /** The ECU sends MDNORM in six bits, of 10 Nm each and of 20 Nm above 630. */
        const val MDNORM_MAX = 1270.0

        /** Reading the scale back from a file that was just rescaled is off by up to a count of the 8-bit maps. */
        private const val SAME_SCALE = 0.01

        /** Null when [kfmiop] stays on its torque scale. [stored] is what a cell keeps of a value: the writer cuts to a whole count. */
        fun of(kfmiop: Kfmiop, tables: List<Pair<TableDefinition, Map3d>>, stored: (AxisDefinition, Double) -> Double): TorqueReference? {
            val factor = kfmiop.torqueScale
            if (!factor.isFinite() || factor <= 0.0 || abs(factor - 1) <= SAME_SCALE) return null
            fun named(name: String) = tables.filter { (definition, _) ->
                definition.tableName.trim().let { it == name || it.startsWith("$name (") } && !definition.kpAddressNote
            }.distinctBy { it.first.zAxis.address }
            val mdnorm = named("MDNORM").firstOrNull()?.let { (definition, map) ->
                val before = map.zAxis.singleOrNull()?.singleOrNull()?.takeIf { it > 0.0 } ?: return@let null
                val wanted = before / factor
                val target = wanted.coerceAtMost(maxOf(before, MDNORM_MAX))
                val below = stored(definition.zAxis, target)
                // The nearest count: past the middle, the same distance again reaches the next one.
                Mdnorm(definition, before, stored(definition.zAxis, 2 * target - below), wanted)
            }
            return TorqueReference(factor, mdnorm, named("KFMDS"))
        }
    }
}
