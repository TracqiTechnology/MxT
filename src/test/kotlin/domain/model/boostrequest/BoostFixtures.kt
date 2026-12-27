package domain.model.boostrequest

import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.writer.BinWriter
import domain.math.map.Map3d
import java.io.File
import java.io.FileInputStream

/** The writer's own encoding, so a proposal is what a write would store. */
internal val writerStorage = ValueStorage(
    range = { axis -> runCatching { BinWriter.encodableRange(axis) }.getOrNull() },
    stored = BinWriter::storedValue,
    decodeRaw = BinWriter::decodeRaw,
)

internal fun readTables(xdf: File, bin: File): List<Pair<TableDefinition, Map3d>> {
    val definitions = FileInputStream(xdf).use { XdfParser.parseToList(it).second }
    return FileInputStream(bin).use { BinParser.parseToList(it, definitions) }
}

internal fun axis(
    address: Int,
    unit: String,
    equation: String,
    indexCount: Int = 0,
    rows: Int = 0,
    columns: Int = 0,
) = AxisDefinition(
    id = "z", type = 0, address = address, indexCount = indexCount, sizeBits = 16, rowCount = rows,
    columnCount = columns, unit = unit, equation = equation, varId = "X", axisValues = emptyList(),
)
