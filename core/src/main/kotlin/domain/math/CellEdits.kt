package domain.math

import domain.math.map.Map3d

/** What was typed into a calculated map, and how far that is from the calculation. */
class CellEdits private constructor(private val typed: Map3d, private val difference: Map3d) {

    /** Number of edited cells on the breakpoints where the values were entered. */
    val count: Int = difference.zAxis.sumOf { row -> row.count { it != 0.0 } }

    fun isTyped(row: Int, column: Int): Boolean =
        difference.zAxis.getOrNull(row)?.getOrNull(column)?.let { it != 0.0 } == true

    /**
     * [calculated], the same calculation again, with the edits on it. On other breakpoints an edit stays at its load and
     * rpm: it runs out linearly towards the breakpoints beside it, as the map itself does, and is held past the ends.
     */
    fun on(calculated: Map3d): Map3d {
        if (calculated.xAxis.contentEquals(typed.xAxis) && calculated.yAxis.contentEquals(typed.yAxis)) return Map3d(typed)
        return Map3d(calculated).also { map ->
            for ((r, row) in map.zAxis.withIndex()) for (c in row.indices) row[c] += difference.lookup(map.xAxis[c], map.yAxis[r])
        }
    }

    companion object {
        /** The edits that make [typed] of [calculated], or null where the two are the same. */
        fun between(calculated: Map3d, typed: Map3d): CellEdits? {
            val difference = Array(calculated.zAxis.size) { r -> Array(calculated.zAxis[r].size) { c -> typed.zAxis[r][c] - calculated.zAxis[r][c] } }
            return if (difference.all { row -> row.all { it == 0.0 } }) null else CellEdits(Map3d(typed), Map3d(calculated.xAxis, calculated.yAxis, difference))
        }

        /**
         * Edits when [typed] comes back from a grid displaying stored-step values ([displayed]) over
         * unrounded [calculated] and [current] (`calculated.with(previousEdits)`): any cell still equal
         * to [displayed] was untouched and keeps its [current] value; only changed cells are recorded.
         */
        fun betweenDisplayed(calculated: Map3d, current: Map3d, displayed: Map3d, typed: Map3d): CellEdits? {
            val merged = Map3d(
                typed.xAxis.copyOf(),
                typed.yAxis.copyOf(),
                Array(typed.zAxis.size) { r ->
                    Array(typed.zAxis[r].size) { c ->
                        if (r < displayed.zAxis.size && c < displayed.zAxis[r].size &&
                            r < current.zAxis.size && c < current.zAxis[r].size &&
                            typed.zAxis[r][c] == displayed.zAxis[r][c]
                        ) current.zAxis[r][c] else typed.zAxis[r][c]
                    }
                }
            )
            return between(calculated, merged)
        }
    }
}

/** This calculated map with [edits] on it, where there are any. */
fun Map3d.with(edits: CellEdits?): Map3d = edits?.on(this) ?: this
