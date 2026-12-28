package domain.model.axisrescaler

import data.parser.xdf.AxisDefinition
import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.TableDefinition
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.sharedaxis.CellStorage
import domain.model.sharedaxis.SharedAxisWritePlan
import domain.model.sharedaxis.SharedAxisWritePlanner
import domain.model.range.RangeQuantity
import domain.port.CalibrationState
import java.io.File
import kotlin.math.abs

/** What the Rescaler's write band offers for a map of the car. */
sealed interface RescalerWrite {
    /** The file stores the axes as it has them: there is nothing to write. */
    data object Nothing : RescalerWrite

    /** The map is one of the torque maps, which Torque & Timing writes together. */
    data object OpenTorqueTiming : RescalerWrite

    /** The map can be copied out but not written, and why. */
    data class Refused(val reason: String) : RescalerWrite

    data class Ready(
        /** The map and every map that follows one of its moved axes, in one batch. */
        val batch: List<Pair<TableDefinition, Map3d>>,
        /** The maps of [batch] as they were read when it was planned: a file that holds others is not written. */
        val from: List<Pair<TableDefinition, Map3d>>,
        /** The maps of [batch] by name, each once, the rescaled one first. */
        val names: List<String>,
        /** How many maps [batch] stores, each once. */
        val mapCount: Int,
        /** What the write leaves alone or cannot do in full, a line each. */
        val notes: List<String>,
    ) : RescalerWrite {
        /** The first few names, with the rest counted. */
        val title: String
            get() = names.take(NAMES_SHOWN).joinToString(" · ") +
                if (names.size > NAMES_SHOWN) " and ${names.size - NAMES_SHOWN} more" else ""

        /** "axes and map", "axes and 3 maps": what the button names. */
        val what: String get() = if (mapCount == 1) "axes and map" else "axes and $mapCount maps"
    }
}

/** The maps Torque & Timing writes together, as the car's definition has them. */
data class TorqueMaps(
    val kfmiop: Pair<TableDefinition, Map3d>? = null,
    val kfmirl: Pair<TableDefinition, Map3d>? = null,
    /** KFZWOP, and its cam-switched twin where the engine has one. */
    val optimumIgnition: List<Pair<TableDefinition, Map3d>> = emptyList(),
) {
    /**
     * Whether Torque & Timing writes [definition]: KFMIOP, KFMIRL, or an optimum-ignition map that stands on an axis
     * of one of them. Maps are told apart by their cells, so another view of the same map is the same map.
     *
     * On ME7 KFZWOP and KFZWOP2 stand on KFMIOP's axes (example/me7/xdf/8D0907551M-20190711.xdf, x and y at lines
     * 2210, 2222, 2251, 2263 and 7175, 7187); the MED17 definitions give KFZWOP axes of its own, so it is not one.
     */
    fun writes(definition: TableDefinition): Boolean {
        val cells = CellStorage(definition.zAxis)
        val torque = listOfNotNull(kfmiop, kfmirl).map { it.first }
        if (torque.any { CellStorage(it.zAxis) == cells }) return true
        val torqueAxes = torque.flatMap { listOfNotNull(it.xAxis, it.yAxis) }
        return optimumIgnition.any { CellStorage(it.first.zAxis) == cells } &&
            listOfNotNull(definition.xAxis, definition.yAxis).any { axis ->
                torqueAxes.any { SharedAxisQuery.sameStorage(it, axis) }
            }
    }

    /** "KFMIOP moves, KFMIRL stays as it is" when [batch] takes one of the two torque maps and not the other. */
    fun apartWarning(batch: List<Pair<TableDefinition, Map3d>>): String? {
        val kfmiop = kfmiop?.first ?: return null
        val kfmirl = kfmirl?.first ?: return null
        val written = batch.mapTo(HashSet()) { CellStorage(it.first.zAxis) }
        val miop = CellStorage(kfmiop.zAxis) in written
        if (miop == (CellStorage(kfmirl.zAxis) in written)) return null
        val (moves, stays) = if (miop) kfmiop to kfmirl else kfmirl to kfmiop
        return "${shortName(moves)} moves, ${shortName(stays)} stays as it is"
    }
}

private const val NAMES_SHOWN = 3

private fun shortName(definition: TableDefinition): String = definition.tableName.substringBefore(" (").trim()

/**
 * What writing [rescaled], the Rescaler's result for the car map [definition] the file holds as [current], takes: every
 * map on each axis it moves, over all the definitions the car has.
 */
fun rescalerWrite(
    definition: TableDefinition,
    current: Map3d,
    rescaled: Map3d,
    calibration: CalibrationState,
    torque: TorqueMaps,
    along: (AxisDefinition) -> RangeQuantity?,
    checkBatch: (File, List<Pair<TableDefinition, Map3d>>) -> Unit,
): RescalerWrite {
    val movesX = moved(definition.xAxis, current.xAxis, rescaled.xAxis)
    val movesY = moved(definition.yAxis, current.yAxis, rescaled.yAxis)
    // A torque map is Torque & Timing's whether or not an axis has been moved here yet.
    if (torque.writes(definition)) return RescalerWrite.OpenTorqueTiming
    if (!movesX && !movesY) return RescalerWrite.Nothing

    val name = shortName(definition)
    if (current.xAxis.size != rescaled.xAxis.size || current.yAxis.size != rescaled.yAxis.size) {
        val rows = current.zAxis.size
        val columns = current.zAxis.firstOrNull()?.size ?: 0
        return RescalerWrite.Refused("$name is $rows × $columns in the file")
    }
    val unstored = listOfNotNull(
        definition.xAxis.takeIf { movesX }?.let { "X" to it },
        definition.yAxis.takeIf { movesY }?.let { "Y" to it },
    ).firstOrNull { (_, axis) -> axis.address == 0 || axis.isVirtual }
    if (unstored != null) return RescalerWrite.Refused("The ${unstored.first} axis of $name is not stored in the file")

    return try {
        val binFile = checkNotNull(calibration.binFile) { "No BIN is loaded" }
        // An axis the file stores as before is the file's axis: none of the maps on it follows.
        val stored = Map3d(
            if (movesX) rescaled.xAxis else current.xAxis,
            if (movesY) rescaled.yAxis else current.yAxis,
            rescaled.zAxis,
        )
        val plan = SharedAxisWritePlanner.planSingleWithSiblings(
            tableDefinitions = calibration.definitionsInBin,
            tables = calibration.tables,
            binFile = binFile,
            primary = definition to stored,
            currentPrimary = current,
            families = calibration.axisFamilies,
            along = along,
            checkBatch = checkBatch,
        )
        val batch = plan.buildBatch()
        checkBatch(binFile, batch)
        val read = calibration.tables + plan.familyMaps.map { it.definition to it.map }
        val written = batch.map { it.first }.distinctBy { CellStorage(it.zAxis) }
        RescalerWrite.Ready(
            batch = batch,
            from = batch.map { (entry, _) ->
                entry to if (entry == definition) current else read.first { it.first == entry }.second
            },
            names = listOf(name) + followerNames(definition, written.drop(1)),
            mapCount = written.size,
            notes = notes(plan, torque.apartWarning(batch)),
        )
    } catch (e: Exception) {
        RescalerWrite.Refused(e.message ?: e.javaClass.simpleName)
    }
}

/** Whether writing [wanted] changes what the file holds of [axis]; an axis that is not stored, whether it differs. */
private fun moved(axis: AxisDefinition?, current: Array<Double>, wanted: Array<Double>): Boolean {
    if (current.size != wanted.size) return true
    val stored = axis?.takeIf { it.address != 0 && !it.isVirtual }
    fun held(value: Double) = stored?.let { BinWriter.storedValue(it, value) } ?: value
    return current.indices.any { abs(held(current[it]) - held(wanted[it])) >= 1e-9 }
}

/** The titles of the maps that follow [primary], by address where a title alone does not tell them apart. */
private fun followerNames(primary: TableDefinition, followers: List<TableDefinition>): List<String> {
    val titles = (followers + primary).groupingBy { it.tableName }.eachCount()
    return followers.map {
        if (titles.getValue(it.tableName) == 1) it.tableName else "${it.tableName} (z 0x${it.zAxis.address.toString(16)})"
    }
}

private fun notes(plan: SharedAxisWritePlan, apart: String?): List<String> = buildList {
    apart?.let(::add)
    for (held in plan.heldAtLimit()) add("${shortName(held.definition)}: ${held.cells} cells held at the limit")
    for (gap in plan.gaps) {
        add("${shortName(gap.after)}: ${gap.byteSize} bytes at 0x${gap.address.toString(16).uppercase()} left alone")
    }
    plan.leftAsIs.forEach { add(it.line) }
}
