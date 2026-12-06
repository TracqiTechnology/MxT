package data.parser.xdf

import domain.math.map.Map3d
import kotlin.math.abs

/**
 * Pure lookup answering: "if this write changes an x/y axis, which OTHER maps
 * read their breakpoints from the same binary storage?" (bug #15).
 *
 * A table axis is shared when another parsed table uses storage with the SAME
 * address AND size (element size and breakpoint count). Linked (type-3) XDF
 * axes resolve to the shared storage address during parsing, so the resolved
 * [AxisDefinition] carries the sharing key. Tables whose z-data lives at the
 * address are pure axis-definition views (the storage itself) and are never
 * listed.
 */
internal object SharedAxisQuery {

    data class SharedAxisImpact(
        /** "x" or "y" of the table being written. */
        val axisLabel: String,
        val address: Int,
        /** Names of other tables whose x or y axis reads the same storage. */
        val affectedTables: List<String>
    )

    /**
     * Names of the OTHER tables whose x/y axis reads the same storage as
     * [axis] (same address, element size and breakpoint count), excluding
     * [excludeTable] and axis-definition views. The public entry point is
     * [data.writer.BinWriter.sharedAxisSiblings].
     */
    fun sharingTables(
        tableDefinitions: List<TableDefinition>,
        axis: AxisDefinition,
        excludeTable: String
    ): List<String> {
        if (axis.address == 0) return emptyList()
        return tableDefinitions.asSequence()
            .filter { it.tableName != excludeTable }
            .filter { it.zAxis.address != axis.address }
            .filter { readsStorage(it, axis) }
            .distinctBy { mapKey(it) }
            .map { it.tableName }
            .toList()
    }

    /**
     * The OTHER maps, by definition, whose x/y axis reads the same storage as
     * [axis]: same-title variants are separate maps (told apart by their z
     * storage), and only the variant that reads [axis] is returned. [written]
     * itself (same title and z storage) and axis-definition views are excluded.
     */
    fun sharingDefinitions(
        tableDefinitions: List<TableDefinition>,
        axis: AxisDefinition,
        written: TableDefinition
    ): List<TableDefinition> {
        if (axis.address == 0) return emptyList()
        return tableDefinitions.asSequence()
            .filter { mapKey(it) != mapKey(written) }
            .filter { it.zAxis.address != axis.address }
            .filter { readsStorage(it, axis) }
            .distinctBy { mapKey(it) }
            .toList()
    }

    /** True when [def]'s x or y axis reads [axis]'s storage (address, element size, count). */
    fun readsStorage(def: TableDefinition, axis: AxisDefinition): Boolean =
        sameStorage(def.xAxis, axis) || sameStorage(def.yAxis, axis)

    /**
     * True when [written] and [sharer] store the same data for a write of [axis]: z-data at the
     * same address with the same rows x columns, element width and (for elements wider than a
     * byte) byte order, and [axis]'s storage on the same dimension of both. The other axis may
     * differ. Writing [written] then writes every byte [sharer] reads there, matching
     * SharedAxisBatch, which leaves out a sibling over the same z.
     */
    fun storesSameData(written: TableDefinition, sharer: TableDefinition, axis: AxisDefinition): Boolean {
        val w = written.zAxis
        val s = sharer.zAxis
        if (w.address != s.address || w.rowCount != s.rowCount || w.columnCount != s.columnCount) return false
        if (w.sizeBits != s.sizeBits || (w.sizeBits > 8 && w.lsbFirst != s.lsbFirst)) return false
        val onX = sameStorage(sharer.xAxis, axis)
        val onY = sameStorage(sharer.yAxis, axis)
        return (!onX || sameStorage(written.xAxis, axis)) &&
            (!onY || sameStorage(written.yAxis, axis))
    }

    /** One map: a title can name several maps (same-title variants); z storage tells them apart. */
    private fun mapKey(def: TableDefinition): Pair<String, Int> = def.tableName to def.zAxis.address

    /** True when [candidate] reads [axis]'s storage (address, element size, count). */
    fun sameStorage(candidate: AxisDefinition?, axis: AxisDefinition): Boolean =
        candidate != null &&
            candidate.address == axis.address &&
            candidate.sizeBits == axis.sizeBits &&
            candidate.indexCount == axis.indexCount

    /**
     * Returns one [SharedAxisImpact] per written axis whose requested values
     * differ from the currently parsed values and whose storage is shared by
     * at least one other table. Identity axis writes (unchanged breakpoints —
     * the common case) produce no impact.
     */
    fun affectedTables(
        tableDefinitions: List<TableDefinition>,
        written: TableDefinition,
        requested: Map3d,
        current: Map3d?
    ): List<SharedAxisImpact> {
        val impacts = mutableListOf<SharedAxisImpact>()

        fun check(label: String, axis: AxisDefinition?, requestedAxis: Array<Double>, currentAxis: Array<Double>?) {
            if (axis == null || axis.address == 0 || requestedAxis.isEmpty()) return
            if (currentAxis != null && axesEqual(requestedAxis, currentAxis)) return
            val sharers = sharingDefinitions(tableDefinitions, axis, written).map { it.tableName }
            if (sharers.isNotEmpty()) {
                impacts += SharedAxisImpact(label, axis.address, sharers)
            }
        }

        check("x", written.xAxis, requested.xAxis, current?.xAxis)
        check("y", written.yAxis, requested.yAxis, current?.yAxis)
        return impacts
    }

    private fun axesEqual(a: Array<Double>, b: Array<Double>): Boolean =
        a.size == b.size && a.indices.all { abs(a[it] - b[it]) < 1e-9 }
}
