package domain.model.me7settings

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.sharedaxis.SharedAxisWritePlanner
import domain.model.wdkugdn.WdkugdnInputs
import domain.port.BinWriteGateway
import domain.port.CalibrationState
import ecu.api.EcuWorkflowDescriptor.SettingsPage
import java.io.File
import kotlin.math.abs

/** A definition and the map read through it. */
typealias SettingsTable = Pair<TableDefinition, Map3d>

/** What one settings page reads from the open revision. */
class SettingsSnapshot(
    val page: SettingsPage,
    /** By the page's name for it, in the page's order. */
    val tables: Map<String, SettingsTable>,
    /** The page's names the definition does not hold in a usable shape. */
    val missing: List<String>,
    private val state: CalibrationState,
) {
    fun value(name: String): Double? = tables[name]?.second?.zAxis?.firstOrNull()?.firstOrNull()

    fun definition(name: String): TableDefinition? = tables[name]?.first

    /**
     * The maps of [proposed] that would change bytes of [file], in the page's order, with any map that has to follow
     * an axis one of them moves. Refuses, by name, a value the file cannot hold: nothing is ever clamped.
     */
    fun prepare(proposed: Map<String, Map3d>, file: File, gateway: BinWriteGateway): Result<List<SettingsTable>> =
        runCatching {
            val moved = mutableListOf<SettingsTable>()
            val changed = page.names.mapNotNull { name ->
                val (definition, current) = tables[name] ?: return@mapNotNull null
                val next = proposed[name] ?: return@mapNotNull null
                require(
                    next.zAxis.size == current.zAxis.size && next.xAxis.size == current.xAxis.size &&
                        next.yAxis.size == current.yAxis.size &&
                        next.zAxis.indices.all { next.zAxis[it].size == current.zAxis[it].size }
                ) { "$name: the map's size cannot change" }
                val axisMoved = listOf(
                    Triple(definition.xAxis, current.xAxis, next.xAxis),
                    Triple(definition.yAxis, current.yAxis, next.yAxis),
                ).map { (axis, was, now) -> checkValues(name, axis, was, now, gateway) }.any { it }
                checkValues(
                    name, definition.zAxis,
                    current.zAxis.flatten().toTypedArray(), next.zAxis.flatten().toTypedArray(), gateway,
                )
                val cells = gateway.changedCellCount(file, definition, next).getOrThrow()
                if (cells == 0 && !axisMoved) return@mapNotNull null
                if (axisMoved) moved += definition to next
                definition to next
            }
            refuseOverlaps(changed)
            changed + followers(moved, changed, file, gateway)
        }

    /** Whether any value of [now] stores other bytes than [was]; refuses one the storage cannot take. */
    private fun checkValues(
        name: String,
        axis: AxisDefinition?,
        was: Array<Double>,
        now: Array<Double>,
        gateway: BinWriteGateway,
    ): Boolean {
        var differs = false
        for (i in now.indices) {
            require(now[i].isFinite()) { "$name: enter a finite number" }
            if (now[i] == was[i]) continue
            requireNotNull(axis?.takeIf { it.address > 0 }) { "$name: the definition stores no such axis" }
            val range = gateway.encodableRange(axis!!)
            require(range == null || now[i] in (range.start - TOLERANCE)..(range.endInclusive + TOLERANCE)) {
                "$name: ${shown(now[i])} is outside ${shown(range!!.start)} to ${shown(range.endInclusive)}"
            }
            if (abs(gateway.storedValue(axis, now[i]) - gateway.storedValue(axis, was[i])) > TOLERANCE) differs = true
        }
        return differs
    }

    /** The writer exempts z-only writes from its overlap checks, so every definition is checked here. */
    private fun refuseOverlaps(changed: List<SettingsTable>) {
        val known = (state.definitionsInBin + state.allTableDefinitions + state.xdfDefinitions + state.a2lDefinitions)
            .distinct()
        for ((definition, next) in changed) {
            val current = tables.values.first { it.first === definition }.second
            val written = buildList {
                add(definition.zAxis.span(z = true))
                definition.xAxis?.takeIf { !next.xAxis.contentEquals(current.xAxis) }?.let { add(it.span(z = false)) }
                definition.yAxis?.takeIf { !next.yAxis.contentEquals(current.yAxis) }?.let { add(it.span(z = false)) }
            }.filterNotNull()
            for (other in known) {
                if (other.tableName == definition.tableName && other.zAxis.address == definition.zAxis.address) continue
                val stored = listOfNotNull(
                    other.zAxis.span(z = true), other.xAxis?.span(z = false), other.yAxis?.span(z = false),
                )
                val clash = written.any { mine ->
                    stored.any { it != mine && it.first <= mine.last && mine.first <= it.last }
                }
                require(!clash) { "${definition.tableName} overlaps ${other.tableName}" }
            }
        }
    }

    /** Maps outside the page that read an axis the write moves, resampled onto it (W1 to W7). */
    private fun followers(
        moved: List<SettingsTable>,
        changed: List<SettingsTable>,
        file: File,
        gateway: BinWriteGateway,
    ): List<SettingsTable> = moved.flatMap { primary ->
        SharedAxisWritePlanner.planSingleWithSiblings(
            tableDefinitions = state.definitionsInBin,
            tables = state.tables,
            binFile = file,
            primary = primary,
            currentPrimary = tables.values.first { it.first === primary.first }.second,
            families = state.axisFamilies,
            checkBatch = gateway::checkBatch,
        ).buildBatch().filter { (definition, _) ->
            changed.none { it.first.zAxis.address == definition.zAxis.address }
        }
    }.distinctBy { it.first.zAxis.address }

    private fun shown(value: Double): String = java.math.BigDecimal.valueOf(value)
        .setScale(2, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()

    private companion object {
        const val TOLERANCE = 1e-9
    }
}

/** The one reader of the settings pages: the page, Setup's "Not found" rows and the draft entry all resolve here. */
object Me7Settings {
    private const val TWO_WORD = "NMAXOG"
    private const val DWELL = "KFTSRL"
    /** Curves over an axis that other maps read, which no settings page writes. */
    val CURVES = setOf("NLLM", "NFSM", "KLDMASRL", "NASNOTKL")

    fun read(state: CalibrationState, page: SettingsPage): SettingsSnapshot {
        val tables = LinkedHashMap<String, SettingsTable>()
        for (name in page.names) {
            val found = state.tables.firstOrNull { (definition, map) ->
                WdkugdnInputs.isNamed(definition.tableName, name) && fits(name, definition) && holds(definition, map)
            } ?: continue
            tables[name] = if (name == TWO_WORD && cells(found.first) == 2) {
                firstWord(found.first) to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(found.second.zAxis[0][0])))
            } else found
        }
        return SettingsSnapshot(page, tables, page.names.filterNot(tables::containsKey), state)
    }

    /** The definitions that hold [page]'s names, before or without a BIN read. */
    fun resolve(definitions: List<TableDefinition>, page: SettingsPage): Map<String, TableDefinition> {
        val found = LinkedHashMap<String, TableDefinition>()
        for (name in page.names) {
            val definition = definitions.firstOrNull { WdkugdnInputs.isNamed(it.tableName, name) && fits(name, it) }
                ?: continue
            found[name] = if (name == TWO_WORD && cells(definition) == 2) firstWord(definition) else definition
        }
        return found
    }

    /** [byte] with [bit] set or cleared and every other bit as it was: a codeword is written as the whole byte. */
    fun withBit(byte: Int, bit: Int, on: Boolean): Int =
        (if (on) byte or (1 shl bit) else byte and (1 shl bit).inv()) and 0xFF

    private fun rows(definition: TableDefinition) = maxOf(definition.zAxis.rowCount, 1)
    private fun columns(definition: TableDefinition) = maxOf(definition.zAxis.columnCount, 1)
    private fun cells(definition: TableDefinition) = rows(definition) * columns(definition)

    private fun fits(name: String, definition: TableDefinition): Boolean {
        val rows = rows(definition)
        val columns = columns(definition)
        return when {
            definition.zAxis.address <= 0 -> false
            name == DWELL -> rows >= 3 &&
                definition.yAxis?.indexCount == rows && definition.xAxis?.indexCount == columns
            name in CURVES -> (rows == 1 && definition.xAxis?.indexCount == columns) ||
                (columns == 1 && definition.yAxis?.indexCount == rows)
            // The WinOLS export gives NMAXOG two words and no axis; the second word is NMXDKPU.
            name == TWO_WORD && rows * columns == 2 -> definition.xAxis == null && definition.yAxis == null
            else -> rows * columns == 1
        }
    }

    private fun holds(definition: TableDefinition, map: Map3d): Boolean =
        map.zAxis.size == rows(definition) && map.zAxis.all { it.size == columns(definition) }

    /** [definition] over its first word only, so that a write leaves the second as it is. */
    private fun firstWord(definition: TableDefinition): TableDefinition = definition.copy(
        zAxis = definition.zAxis.copy(indexCount = 1, rowCount = 1, columnCount = 1),
    )
}

/** The bytes [this] is stored in, or null when it is stored nowhere. */
internal fun AxisDefinition.span(z: Boolean): LongRange? {
    if (address <= 0 || (!z && (isVirtual || indexCount <= 0))) return null
    val element = maxOf(sizeBits / 8, 1).toLong()
    val step = element + maxOf(minorStrideBits / 8, 0)
    val rows = maxOf(rowCount, 1).toLong()
    val columns = maxOf(columnCount, 1).toLong()
    val last = when {
        !z -> (indexCount - 1) * step
        isColumnMajor -> (rows * columns - 1) * step
        else -> (rows - 1) * maxOf(columns * step, (majorStrideBits / 8).toLong()) + (columns - 1) * step
    }
    return address.toLong() until address + last + element
}
