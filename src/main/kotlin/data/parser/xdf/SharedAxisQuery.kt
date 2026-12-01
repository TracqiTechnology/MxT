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
            .filter { sameStorage(it.xAxis, axis) || sameStorage(it.yAxis, axis) }
            .map { it.tableName }
            .distinct()
            .toList()
    }

    private fun sameStorage(candidate: AxisDefinition?, axis: AxisDefinition): Boolean =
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
            val sharers = sharingTables(tableDefinitions, axis, written.tableName)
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
