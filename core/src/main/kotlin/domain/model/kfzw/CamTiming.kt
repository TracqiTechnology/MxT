package domain.model.kfzw

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d

/**
 * An ME7 with an intake cam of two positions holds its timing twice (%ZWGRU, %MDBAS): KFZW and KFZWOP for the cam at
 * rest, KFZW2 and KFZWOP2 for the cam switched. The cam factor fnwue blends them: 0 is the first map alone, 1 the second.
 */
object CamTiming {

    /** Below this share of a map in the ignition angle, correcting the other one alone comes within a tenth of the correction. */
    private const val LEAST_SHARE = 0.1

    /** The map the ECU reads in the place of [atRest] with the cam switched: it stands on the same breakpoints. */
    fun switched(atRest: Pair<TableDefinition, Map3d>?, tables: List<Pair<TableDefinition, Map3d>>): Pair<TableDefinition, Map3d>? {
        val (definition, map) = atRest ?: return null
        val name = NAME.find(definition.tableName.trim())?.groupValues?.get(1)?.uppercase() ?: return null
        val second = Regex("^\\[?${name}2(?![A-Z0-9_])", RegexOption.IGNORE_CASE)
        return tables.firstOrNull { (other, values) ->
            second.containsMatchIn(other.tableName.trim()) && !other.kpAddressNote &&
                other.zAxis.address != definition.zAxis.address &&
                same(other.xAxis, definition.xAxis) && same(other.yAxis, definition.yAxis) &&
                values.zAxis.size == map.zAxis.size && values.zAxis.firstOrNull()?.size == map.zAxis.firstOrNull()?.size
        }
    }

    /** Whether a sample logged with [camFactor] says something about the map for [switched]. A log without the factor speaks for both. */
    fun counts(camFactor: Double, switched: Boolean): Boolean =
        !camFactor.isFinite() || (if (switched) camFactor else 1 - camFactor) >= LEAST_SHARE

    private val NAME = Regex("^\\[?(KFZW(?:OP)?)(?![A-Z0-9_])", RegexOption.IGNORE_CASE)

    private fun same(a: AxisDefinition?, b: AxisDefinition?) =
        a != null && b != null && a.address == b.address && a.sizeBits == b.sizeBits && a.indexCount == b.indexCount && a.equation == b.equation
}
