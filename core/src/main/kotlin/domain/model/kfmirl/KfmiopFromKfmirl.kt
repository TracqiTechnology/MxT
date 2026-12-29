package domain.model.kfmirl

import domain.math.CellEdits
import domain.math.map.Map3d
import domain.math.with

/** Resolve the two directions once. Each hand-edited cell takes precedence on its own grid. */
object KfmiopFromKfmirl {
    fun kfmirlFollowing(
        typedKfmiop: Map3d,
        edits: CellEdits?,
        kfmirlBase: Map3d,
        calculated: Map3d,
    ): Map3d {
        if (edits == null) return calculated
        val followed = KfmirlInverse.calculate(typedKfmiop, kfmirlBase)
        return Map3d(calculated.xAxis, calculated.yAxis, Array(calculated.zAxis.size) { row ->
            val rpm = calculated.yAxis[row]
            if (typedKfmiop.rpmRowsAt(rpm).any { typedKfmiop.hasEdit(edits, it) }) followed.zAxis[row] else calculated.zAxis[row]
        })
    }

    /** On a followed grid only the recorded hand cells override the recalculated row. */
    fun retainTyped(followed: Map3d, typed: Map3d, edits: CellEdits?): Map3d {
        if (edits == null) return followed
        return Map3d(followed).also { map ->
            map.zAxis.forEachIndexed { r, row ->
                row.indices.filter { edits.isTyped(r, it) }.forEach { c -> row[c] = typed.zAxis[r][c] }
            }
        }
    }

    fun kfmiopFollowing(kfmiop: Map3d, iopEdits: CellEdits?, kfmirl: Map3d, irlEdits: CellEdits): Map3d {
        val seeded = kfmiop.with(iopEdits)
        return Map3d(seeded).also { result ->
            for ((row, rpm) in seeded.yAxis.withIndex()) {
                val rows = kfmirl.rpmRowsAt(rpm)
                if (rows.none { kfmirl.hasEdit(irlEdits, it) }) continue
                val loadByTorque = kfmirl.xAxis.map { torque -> kfmirl.lookup(torque, rpm) }
                for ((column, load) in seeded.xAxis.withIndex()) {
                    if (iopEdits?.isTyped(row, column) == true) continue
                    inverseInRange(loadByTorque, kfmirl.xAxis, load)?.let { result.zAxis[row][column] = it }
                }
            }
        }
    }

    private fun Map3d.hasEdit(edits: CellEdits, row: Int): Boolean = xAxis.indices.any { edits.isTyped(row, it) }

    private fun Map3d.rpmRowsAt(rpm: Double): IntRange {
        val high = yAxis.indexOfFirst { it >= rpm }
        return when {
            high < 0 -> IntRange.EMPTY
            yAxis[high] == rpm -> high..high
            high == 0 -> IntRange.EMPTY
            else -> (high - 1)..high
        }
    }

    private fun inverseInRange(loads: List<Double>, torques: Array<Double>, target: Double): Double? {
        for (i in 0 until loads.lastIndex) {
            val from = loads[i]
            val to = loads[i + 1]
            if (from != to && target in minOf(from, to)..maxOf(from, to)) {
                return torques[i] + (target - from) / (to - from) * (torques[i + 1] - torques[i])
            }
        }
        return null
    }
}
