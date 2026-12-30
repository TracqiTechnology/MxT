package domain.model.carcheck

import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.port.BinCopyRefused
import domain.port.BinWriteGateway
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

internal const val CAR_CHECK_TEMP_PREFIX = "mxt-car-check-"

sealed interface MapWriteBack {
    data object WrittenBack : MapWriteBack
    data class Failed(val reason: String) : MapWriteBack
}

sealed interface CarCheckResult {
    data class Checked(val maps: Map<TableDefinition, MapWriteBack>) : CarCheckResult {
        val writtenBack: Int get() = maps.values.count { it == MapWriteBack.WrittenBack }
    }

    /** A reason about the whole file pair is shown once and never filters the workflow. */
    data class Unavailable(val reason: String) : CarCheckResult
}

/** Check one set of maps. Each write starts with the same original BIN bytes. */
suspend fun checkCarMaps(
    bin: File,
    definitions: Collection<TableDefinition>,
    writer: BinWriteGateway,
): CarCheckResult = checkCarSteps(bin, listOf(definitions.toList()), writer)

/** Try the whole set first. Localize a refusal by step, then split refused batches. */
suspend fun checkCarSteps(
    bin: File,
    steps: List<List<TableDefinition>>,
    writer: BinWriteGateway,
): CarCheckResult {
    val definitions = steps.flatten().distinct()
    if (definitions.isEmpty()) return CarCheckResult.Checked(emptyMap())
    return try {
        val original = bin.readBytes()
        val values = BinParser.parseToList(ByteArrayInputStream(original), definitions)
        if (values.all { (_, map) -> map.zAxis.isEmpty() }) {
            return CarCheckResult.Unavailable("No maps could be read from this BIN and definition.")
        }
        val maps = definitions.zip(values).toMap()
        val copy = Files.createTempFile(CAR_CHECK_TEMP_PREFIX, ".bin")
        try {
            val results = linkedMapOf<TableDefinition, MapWriteBack>()
            suspend fun write(owned: List<TableDefinition>) {
                currentCoroutineContext().ensureActive()
                Files.copy(ByteArrayInputStream(original), copy, REPLACE_EXISTING)
                val batch = owned.map(maps::getValue)
                writer.writeBatchToCheckCopy(copy.toFile(), batch)
                val after = Files.readAllBytes(copy)
                for ((definition, value) in owned.zip(batch)) {
                    results[definition] = if (value.first.storedBytesMatch(original, after)) MapWriteBack.WrittenBack
                    else MapWriteBack.Failed("bytes changed")
                }
            }
            suspend fun writeOne(definition: TableDefinition) {
                try {
                    write(listOf(definition))
                } catch (e: IllegalArgumentException) {
                    results[definition] = MapWriteBack.Failed(e.message ?: "Write refused")
                }
            }
            suspend fun tryBatch(owned: List<TableDefinition>): Boolean = try {
                write(owned)
                true
            } catch (_: IllegalArgumentException) {
                false
            }
            suspend fun checkBatch(owned: List<TableDefinition>, alreadyRefused: Boolean = false) {
                when {
                    owned.isEmpty() -> Unit
                    owned.size == 1 -> writeOne(owned.single())
                    !alreadyRefused && tryBatch(owned) -> Unit
                    else -> {
                        val midpoint = owned.size / 2
                        checkBatch(owned.subList(0, midpoint))
                        checkBatch(owned.subList(midpoint, owned.size))
                    }
                }
            }
            if (definitions.size == 1) {
                writeOne(definitions.single())
            } else if (!tryBatch(definitions)) {
                for (step in steps) {
                    val missing = step.distinct().filterNot(results::containsKey)
                    checkBatch(missing, alreadyRefused = missing == definitions)
                }
            }
            CarCheckResult.Checked(results)
        } finally {
            Files.deleteIfExists(copy)
        }
    } catch (e: BinCopyRefused) {
        CarCheckResult.Unavailable(e.message ?: "The BIN and definition could not be checked.")
    } catch (_: IOException) {
        CarCheckResult.Unavailable("The BIN could not be read and written back.")
    }
}

private fun TableDefinition.storedBytesMatch(before: ByteArray, after: ByteArray): Boolean =
    listOfNotNull(xAxis, yAxis).filterNot { it.isVirtual }.all { it.storedBytesMatch(before, after, z = false) } &&
        zAxis.storedBytesMatch(before, after, z = true)

private fun AxisDefinition.storedBytesMatch(before: ByteArray, after: ByteArray, z: Boolean): Boolean {
    val elementBytes = (sizeBits / 8).coerceAtLeast(1)
    val step = elementBytes + (minorStrideBits / 8).coerceAtLeast(0)
    val rows = if (z) rowCount.coerceAtLeast(1) else 1
    val columns = if (z) columnCount.coerceAtLeast(1) else indexCount
    val rowStep = maxOf(columns.toLong() * step, majorStrideBits / 8L)
    for (row in 0 until rows) {
        for (column in 0 until columns) {
            val offset = address.toLong() + if (z && isColumnMajor) {
                (column.toLong() * rows + row) * step
            } else {
                row * rowStep + column.toLong() * step
            }
            if (offset < 0 || offset + elementBytes > minOf(before.size, after.size)) return false
            for (byte in offset.toInt() until offset.toInt() + elementBytes) {
                if (before[byte] != after[byte]) return false
            }
        }
    }
    return true
}
