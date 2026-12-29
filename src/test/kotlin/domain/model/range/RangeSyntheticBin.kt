package domain.model.range

import data.adapter.FileBinWriteGateway
import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.port.CalibrationState
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.io.FileInputStream

/**
 * A small BIN with hand-made axes and maps, all 16-bit little-endian. Breakpoints and cells are written and read
 * here as raw counts, without MxT's writer or parser, so a test can tell what the bytes hold.
 */
class RangeSyntheticBin {

    val file: File = File.createTempFile("mxt-range", ".bin").apply {
        deleteOnExit()
        writeBytes(ByteArray(SIZE))
    }

    val definitions = mutableListOf<TableDefinition>()

    /** An axis of raw [counts] at [address], [perCount] engineering units each. */
    fun axis(id: String, address: Int, counts: List<Int>, perCount: Double = 1.0): AxisDefinition {
        put(address, counts)
        return AxisDefinition(
            id = id, type = 0, address = address, indexCount = counts.size, sizeBits = 16,
            rowCount = 1, columnCount = counts.size, unit = "%", equation = "$perCount * X", varId = "X",
            axisValues = emptyList()
        )
    }

    /** A signed map with one row per y breakpoint, its cells given as raw counts. */
    fun map(
        name: String,
        address: Int,
        x: AxisDefinition,
        y: AxisDefinition,
        rows: List<List<Int>>,
        perCount: Double = 1.0,
        unit: String = "-",
        description: String = name,
    ): TableDefinition {
        put(address, rows.flatten())
        val z = AxisDefinition(
            id = "z", type = 1, address = address, indexCount = x.indexCount * y.indexCount, sizeBits = 16,
            rowCount = y.indexCount, columnCount = x.indexCount, unit = unit, equation = "$perCount * X",
            varId = "X", axisValues = emptyList()
        )
        return TableDefinition(name, description, x, y, z).also(definitions::add)
    }

    fun tables(): List<Pair<TableDefinition, Map3d>> =
        FileInputStream(file).use { BinParser.parseToList(it, definitions) }

    fun calibration(): CalibrationState =
        CalibrationState(tables = tables(), tableDefinitions = definitions.toList(), binFile = file)

    fun gateway(target: WriteTarget = WriteTarget.Refused("test")): FileBinWriteGateway = FileBinWriteGateway(
        writeTargetFlow = MutableStateFlow(target),
        knownDefinitionsProvider = { definitions.toList() },
    )

    /** The signed raw numbers at [address]. */
    fun counts(address: Int, size: Int): List<Int> {
        val bytes = file.readBytes()
        return List(size) { i ->
            val low = bytes[address + 2 * i].toInt() and 0xFF
            val high = bytes[address + 2 * i + 1].toInt()
            (high shl 8) or low
        }
    }

    private fun put(address: Int, counts: List<Int>) {
        val bytes = file.readBytes()
        counts.forEachIndexed { i, value ->
            bytes[address + 2 * i] = (value and 0xFF).toByte()
            bytes[address + 2 * i + 1] = ((value shr 8) and 0xFF).toByte()
        }
        file.writeBytes(bytes)
    }

    companion object {
        private const val SIZE = 0x4000

        /** A row of a Range page whose anchors are the maps named [anchors]. */
        fun row(
            id: String,
            anchorAxis: RangeAnchorAxis,
            vararg anchors: String,
            quantity: RangeQuantity = RangeQuantity.LOAD,
        ) = RangeAxisSpec(
            id = id, label = id, quantity = quantity, unit = "%", anchorAxis = anchorAxis,
            anchors = { tables -> anchors.mapNotNull { name -> tables.firstOrNull { it.first.tableName == name } } },
            missingMapName = anchors.firstOrNull() ?: id, previewTitle = id,
        )

        /** Kinds by the first word of the map's name. */
        fun kindByName(definition: TableDefinition): RangeMapKind = when (definition.tableName.substringBefore(' ')) {
            "IGN" -> RangeMapKind.IGNITION
            "LAMBDA" -> RangeMapKind.LAMBDA_TARGET
            "FUEL" -> RangeMapKind.FUEL_MASS
            else -> RangeMapKind.OTHER
        }
    }
}

/** Drive the shared writer with the explicit breakpoint rows used by the family and corpus tests. */
fun planSharedAxisRows(
    axes: List<RangeAxis>,
    choices: Map<String, Map<RangeStorageKey, List<Double>>>,
    calibration: CalibrationState,
    gateway: domain.port.BinWriteGateway,
): domain.model.sharedaxis.SharedAxisWritePlan {
    val rows = axes.flatMap { row ->
        row.storages.mapNotNull { storage ->
            val typed = choices[row.id]?.get(storage.key) ?: return@mapNotNull null
            if (typed == storage.breakpoints) return@mapNotNull null
            val stored = RangeRow.validate(storage.axis, storage.breakpoints, typed, storage.owner.first.tableName, gateway)
                .getOrThrow()
            Triple(storage, row.spec.quantity, stored)
        }
    }
    val quantities = rows.associate { (storage, quantity, _) -> storage.key to quantity }
    val replacements = rows.associate { (storage, _, values) -> storage.key to values.toTypedArray() }
    val writes = rows.map { it.first.owner }.distinctBy { it.first.zAxis.address }.map { (definition, map) ->
        val x = definition.xAxis?.let { RangeStorageKey(it) }
        val y = definition.yAxis?.let { RangeStorageKey(it) }
        val mode = domain.model.sharedaxis.PastTop.of(
            quantities[x], quantities[y], calibration.axisFamilies.isIgnition(definition),
        )
        definition to data.writer.SharedAxisBatch.atStorageLimit(
            definition, data.writer.SharedAxisBatch.fill(map, replacements[x], replacements[y], mode),
        ).first
    }
    return domain.model.sharedaxis.SharedAxisWritePlanner.planBatchWithSiblings(
        tableDefinitions = calibration.definitionsInBin, tables = calibration.tables, binFile = calibration.binFile,
        writes = writes, families = calibration.axisFamilies, along = { quantities[RangeStorageKey(it)] },
        checkBatch = gateway::checkBatch,
    )
}
