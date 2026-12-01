package data.parser.xdf

import domain.math.map.Map3d
import kotlin.math.abs

/**
 * Pure lookup answering: "if this write changes an x/y axis, which OTHER maps
 * read their breakpoints from the same binary address?" (bug #15).
 *
 * Linked (type-3) XDF axes resolve to the shared storage address during
 * parsing, so [AxisDefinition.address] is the sharing key.
 */
object SharedAxisQuery {

    data class SharedAxisImpact(
        /** "x" or "y" of the table being written. */
        val axisLabel: String,
        val address: Int,
        /** Names of other tables whose x or y axis reads the same address. */
        val affectedTables: List<String>
    )

    /**
     * Returns one [SharedAxisImpact] per written axis whose requested values
     * differ from the currently parsed values and whose storage address is
     * shared by at least one other table. Identity axis writes (unchanged
     * breakpoints — the common case) produce no impact.
     *
     * Tables whose z-data lives at the address are pure axis-definition
     * tables (the storage itself) and are not listed; the table being
     * written is excluded as well.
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
            val sharers = tableDefinitions.asSequence()
                .filter { it.tableName != written.tableName }
                .filter { it.zAxis.address != axis.address }
                .filter { it.xAxis?.address == axis.address || it.yAxis?.address == axis.address }
                .map { it.tableName }
                .distinct()
                .toList()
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
