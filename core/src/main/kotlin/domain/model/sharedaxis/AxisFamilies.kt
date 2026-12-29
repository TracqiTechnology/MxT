package domain.model.sharedaxis

import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.range.RangeStorageKey
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap

/** Where a map of an axis family comes from. */
sealed interface AxisMapSource {
    /** The definition in use. */
    data object InUse : AxisMapSource

    /** Another definition the car has for the same software, also where the app shows its map with those in use. */
    data class Definition(val id: String, val name: String) : AxisMapSource

    /** No definition lists it: it was found in the file as a copy of [of]. */
    data class FoundCopy(val of: TableDefinition) : AxisMapSource
}

/** One map stored on an axis, with the definition that reads it and the map as the file holds it. */
data class AxisFamilyMap(val definition: TableDefinition, val map: Map3d, val source: AxisMapSource)

/** Two unlisted map-sized slots after [after] that the identity test does not take for its copies. */
data class AxisGap(val after: TableDefinition, val address: Int, val byteSize: Int)

/** A definition, one map of it or a found copy that adds nothing to a family, and why. A found copy has no [id]. */
data class LeftOutDefinition(val id: String?, val name: String, val reason: String)

/**
 * A definition whose DS1 tables the file can neither confirm nor refute, with those of its tables that a write leaves
 * as they are.
 */
data class LeftAsIs(val id: String, val name: String, val tables: List<TableDefinition>) {
    val count: Int get() = tables.size

    /** The one wording every page uses. */
    val line: String get() = "$name: $count ${if (count == 1) "table left as it is" else "tables left as they are"}"
}

/** Every map MxT knows to be stored on one axis. */
data class AxisFamily(
    val storage: RangeStorageKey,
    val maps: List<AxisFamilyMap>,
    val gaps: List<AxisGap> = emptyList(),
    val leftOut: List<LeftOutDefinition> = emptyList(),
    val leftAsIs: List<LeftAsIs> = emptyList(),
) {
    val mapCount: Int get() = maps.size
}

/** The maps of another definition of the car, decoded from the same bytes as the maps in use. */
data class DefinitionTables(val id: String, val name: String, val tables: List<Pair<TableDefinition, Map3d>>)

/** The cells one map stores, which tells two readings of the same map from two maps. */
internal data class CellStorage(val address: Int, val rows: Int, val columns: Int, val sizeBits: Int) {
    constructor(z: AxisDefinition) : this(z.address, maxOf(z.rowCount, 1), maxOf(z.columnCount, 1), z.sizeBits)

    val byteSize: Int get() = rows * columns * (sizeBits / 8)

    fun overlaps(other: CellStorage): Boolean =
        address < other.address + other.byteSize && other.address < address + byteSize
}

/**
 * The maps of each axis, over every definition the open car has for its software.
 *
 * Another definition counts on an axis when it lists at least one map the definition in use has there: nothing in a
 * definition names its software, and definitions for other software place their maps elsewhere. A map is counted once,
 * by its cells; the definition in use wins, then the order of the car's definitions. The maps the app shows from
 * another definition ([joined]) always count, and prove nothing about that definition's other maps unless the axis
 * has no map of the definition in use.
 *
 * Where [hasUnlistedCopies] asks, two map-sized slots no counted definition lists, straight after a listed map, are
 * that map's two copies when the second one is byte-identical to it. A slot pair that fails this is reported and left
 * alone. Blank flash proves nothing, so a blank map has no copies.
 *
 * A map from outside the definition in use that the write would refuse ([refusal]) is left out with that reason, so
 * [AxisFamily.mapCount] promises no more than a write takes.
 */
class AxisFamilies(
    private val inUse: List<Pair<TableDefinition, Map3d>> = emptyList(),
    private val others: List<DefinitionTables> = emptyList(),
    private val unreadable: List<LeftOutDefinition> = emptyList(),
    /** The maps among [inUse] that the definition in use does not list itself. */
    private val joined: Set<TableDefinition> = emptySet(),
    /** The bytes the maps were decoded from. */
    private val bytes: ByteArray? = null,
    private val hasUnlistedCopies: (TableDefinition) -> Boolean = { false },
    /** Ignition maps stop at a floor when they are extended past the old top ([PastTop]). */
    val isIgnition: (TableDefinition) -> Boolean = { false },
    /** Why a write would refuse a map that is not in the definition in use, or null when it takes it. */
    private val refusal: (TableDefinition) -> String? = { null },
    /** The library's DS1 definitions the file cannot judge. Their tables are never decoded or written. */
    private val unjudged: List<LeftAsIs> = emptyList(),
) {
    private val families = ConcurrentHashMap<RangeStorageKey, AxisFamily>()

    fun on(axis: AxisDefinition): AxisFamily {
        val key = RangeStorageKey(axis)
        return families.getOrPut(key) { build(key, axis) }
    }

    /**
     * An anchor known only to another definition. The caller identifies a common reference map by symbol;
     * matching its cell and axis storage ties the alternate definition to the software in use.
     */
    fun libraryAnchor(
        matches: (TableDefinition) -> Boolean,
        reference: (TableDefinition) -> Boolean,
    ): Pair<TableDefinition, Map3d>? {
        val references = inUse.map { it.first }.filter(reference)
        return others.firstNotNullOfOrNull { other ->
            val sameSoftware = other.tables.any { (def, _) ->
                reference(def) && references.any { own ->
                    CellStorage(own.zAxis) == CellStorage(def.zAxis) &&
                        def.xAxis?.let { SharedAxisQuery.sameStorage(own.xAxis, it) } == true &&
                        def.yAxis?.let { SharedAxisQuery.sameStorage(own.yAxis, it) } == true
                }
            }
            if (sameSoftware) other.tables.firstOrNull { matches(it.first) && refusal(it.first) == null } else null
        }
    }

    /** An already matched alternate anchor seeds its family when the active definition lacks it. */
    fun withLibraryAnchor(anchor: Pair<TableDefinition, Map3d>): AxisFamilies {
        if (inUse.any { it.first == anchor.first }) return this
        return AxisFamilies(
            inUse = inUse + anchor, others = others, unreadable = unreadable, joined = joined + anchor.first,
            bytes = bytes, hasUnlistedCopies = hasUnlistedCopies, isIgnition = isIgnition, refusal = refusal,
            unjudged = unjudged,
        )
    }

    private fun build(key: RangeStorageKey, axis: AxisDefinition): AxisFamily {
        fun onAxis(definition: TableDefinition) =
            SharedAxisQuery.sameStorage(definition.xAxis, axis) || SharedAxisQuery.sameStorage(definition.yAxis, axis)

        fun mapsOnAxis(tables: List<Pair<TableDefinition, Map3d>>) =
            tables.filter { (definition, map) -> map.zAxis.isNotEmpty() && onAxis(definition) }

        val maps = LinkedHashMap<CellStorage, AxisFamilyMap>()
        for ((definition, map) in mapsOnAxis(inUse)) {
            maps.putIfAbsent(CellStorage(definition.zAxis), AxisFamilyMap(definition, map, sourceOf(definition)))
        }
        val own = maps.filterValues { it.source == AxisMapSource.InUse }.keys.ifEmpty { maps.keys }.toSet()
        val leftOut = unreadable.toMutableList()
        val counted = mutableListOf<DefinitionTables>()
        for (other in others) {
            val there = mapsOnAxis(other.tables)
            if (there.none { CellStorage(it.first.zAxis) in own }) {
                // Nothing of it is left out where every map it has here is joined.
                if (there.isEmpty() || there.any { CellStorage(it.first.zAxis) !in maps }) {
                    leftOut += LeftOutDefinition(other.id, other.name, "lists no map the definition in use has on this axis")
                }
                continue
            }
            counted += other
            for ((definition, map) in there) {
                val cells = CellStorage(definition.zAxis)
                if (cells in maps) continue
                val clash = maps.entries.firstOrNull { it.key.overlaps(cells) }
                if (clash != null) {
                    leftOut += LeftOutDefinition(
                        other.id, other.name,
                        "'${definition.tableName}' overlaps '${clash.value.definition.tableName}'",
                    )
                    continue
                }
                val refused = refusal(definition)
                if (refused != null) {
                    leftOut += LeftOutDefinition(other.id, other.name, "'${definition.tableName}': $refused")
                    continue
                }
                maps[cells] = AxisFamilyMap(definition, map, AxisMapSource.Definition(other.id, other.name))
            }
        }
        val gaps = mutableListOf<AxisGap>()
        val (refusedCopies, copies) = foundCopies(maps.values.toList(), inUse + counted.flatMap { it.tables }, gaps)
            .map { it to refusal(it.definition) }
            .partition { it.second != null }
        refusedCopies.forEach { (copy, reason) ->
            leftOut += LeftOutDefinition(null, copy.definition.tableName, reason!!)
        }
        val written = maps.keys + copies.map { CellStorage(it.first.definition.zAxis) }
        val leftAsIs = unjudged.mapNotNull { definition ->
            val there = definition.tables.filter { onAxis(it) && CellStorage(it.zAxis) !in written }
                .distinctBy { CellStorage(it.zAxis) }
            if (there.isEmpty()) null else definition.copy(tables = there)
        }
        return AxisFamily(key, maps.values + copies.map { it.first }, gaps, leftOut, leftAsIs)
    }

    private fun sourceOf(definition: TableDefinition): AxisMapSource {
        if (definition !in joined) return AxisMapSource.InUse
        val from = others.firstOrNull { other -> other.tables.any { it.first == definition } }
        return from?.let { AxisMapSource.Definition(it.id, it.name) } ?: AxisMapSource.InUse
    }

    private fun foundCopies(
        maps: List<AxisFamilyMap>,
        listedTables: List<Pair<TableDefinition, Map3d>>,
        gaps: MutableList<AxisGap>,
    ): List<AxisFamilyMap> {
        val file = bytes ?: return emptyList()
        val candidates = maps.filter { hasUnlistedCopies(it.definition) && it.definition.zAxis.isPacked }
        if (candidates.isEmpty()) return emptyList()
        val listed = listedTables.flatMap { storedRanges(it.first) }
        fun isListed(from: Int, until: Int) = listed.any { from < it.last + 1 && it.first < until }

        return candidates.flatMap { original ->
            val cells = CellStorage(original.definition.zAxis)
            val size = cells.byteSize
            val first = cells.address + size
            val end = first + 2 * size
            if (size <= 0 || end > file.size || isListed(first, end)) return@flatMap emptyList()
            val own = file.copyOfRange(cells.address, first)
            val isBlank = own.all { it == 0.toByte() } || own.all { it == 0xFF.toByte() }
            if (isBlank || !own.contentEquals(file.copyOfRange(first + size, end))) {
                gaps += AxisGap(original.definition, first, 2 * size)
                return@flatMap emptyList()
            }
            listOf(first, first + size).map { address ->
                val copy = original.definition.copy(zAxis = original.definition.zAxis.copy(address = address))
                AxisFamilyMap(copy, decode(file, copy), AxisMapSource.FoundCopy(original.definition))
            }
        }
    }

    private fun decode(file: ByteArray, definition: TableDefinition): Map3d =
        BinParser.parseToList(ByteArrayInputStream(file), listOf(definition)).single().second

    /** Rows of cells with nothing between them, so that the next map can start where this one ends. */
    private val AxisDefinition.isPacked: Boolean
        get() = !isColumnMajor && minorStrideBits == 0 &&
            (majorStrideBits == 0 || majorStrideBits == maxOf(columnCount, 1) * sizeBits)

    private fun storedRanges(definition: TableDefinition): List<IntRange> {
        val z = CellStorage(definition.zAxis)
        val axes = listOfNotNull(definition.xAxis, definition.yAxis)
            .filter { it.address > 0 && it.indexCount > 0 }
            .map { it.address until it.address + it.indexCount * (it.sizeBits / 8) }
        return axes + listOf(z.address until z.address + z.byteSize)
    }

    companion object {
        /** No definitions: a write takes the maps of the definition it is planned with. */
        val NONE = AxisFamilies()
    }
}
