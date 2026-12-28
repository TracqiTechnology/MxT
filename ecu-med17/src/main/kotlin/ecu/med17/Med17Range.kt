package ecu.med17

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.fueltrim.RkwTableMetadata
import domain.model.range.RangeAnchorAxis
import domain.model.range.RangeAxisSpec
import domain.model.range.RangeMapKind
import domain.model.range.RangeQuantity
import domain.model.range.RangeSpec
import ecu.api.MapWriteTargetPolicy.CalibrationMapFamily

/** What MED17's Range step stretches: the axes of its fuel mass factor, ignition and lambda target maps. */
internal object Med17Range {

    private val CRANK_ANGLE = Regex("""grad\s*kw|°\s*(crk|kw)""", RegexOption.IGNORE_CASE)

    private fun kindOf(definition: TableDefinition): RangeMapKind {
        val name = definition.tableName.trim()
        val description = definition.tableDescription.trim()
        val deltaLambda = listOf(name, description).any { it.contains("delta lambda", ignoreCase = true) }
        val lambdaTarget = !deltaLambda && (
            name.startsWith("KFLBTS", ignoreCase = true) || description.startsWith("KFLBTS", ignoreCase = true) ||
                name.contains("lambda", ignoreCase = true)
            )
        return when {
            CRANK_ANGLE.containsMatchIn(definition.zAxis.unit) -> RangeMapKind.IGNITION
            lambdaTarget -> RangeMapKind.LAMBDA_TARGET
            RkwTableMetadata.isRkwTable(definition.tableName, definition.tableDescription) -> RangeMapKind.FUEL_MASS
            else -> RangeMapKind.OTHER
        }
    }

    fun isIgnition(definition: TableDefinition): Boolean = kindOf(definition) == RangeMapKind.IGNITION

    private fun family(family: CalibrationMapFamily): (List<Pair<TableDefinition, Map3d>>) -> List<Pair<TableDefinition, Map3d>> =
        { tables ->
            val catalog = Ds1MapWriteTargetPolicy.discoverTargets(family, tables)
            catalog.nativeTables +
                (catalog.gasolineSlots + catalog.ethanolSlots).map { it.definition to it.map }
        }

    private val lambdaTarget: (List<Pair<TableDefinition, Map3d>>) -> List<Pair<TableDefinition, Map3d>> = { tables ->
        listOfNotNull(Med17MapCatalog.resolveCanonicalMap("KFLBTS", tables, hack5120 = false))
    }

    val spec = RangeSpec(
        axes = listOf(
            RangeAxisSpec(
                id = "fuel-mass-load", label = "Load · fuel mass", quantity = RangeQuantity.LOAD, unit = "%",
                anchorAxis = RangeAnchorAxis.X, anchors = family(CalibrationMapFamily.RKW_TRIM),
                missingMapName = "rk_w", previewTitle = "Fuel mass factor"
            ),
            RangeAxisSpec(
                id = "ignition-load", label = "Load · ignition", quantity = RangeQuantity.LOAD, unit = "%",
                anchorAxis = RangeAnchorAxis.X, anchors = family(CalibrationMapFamily.KFZW_MAIN),
                missingMapName = "KFZW", previewTitle = "KFZW"
            ),
            RangeAxisSpec(
                id = "lambda-target-load", label = "Load · lambda target", quantity = RangeQuantity.LOAD, unit = "%",
                anchorAxis = RangeAnchorAxis.X, anchors = lambdaTarget,
                missingMapName = "KFLBTS", previewTitle = "KFLBTS"
            ),
            RangeAxisSpec(
                id = "fuel-mass-rpm", label = "RPM · fuel mass", quantity = RangeQuantity.RPM, unit = "rpm",
                anchorAxis = RangeAnchorAxis.Y, anchors = family(CalibrationMapFamily.RKW_TRIM),
                missingMapName = "rk_w", previewTitle = "Fuel mass factor"
            ),
        ),
        kindOf = ::kindOf,
    )
}
