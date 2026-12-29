package domain.model.maf

import domain.math.map.Map3d

/** One logged row: the throttle angle and engine speed KFMLDMX is read at, and the airflow there (kg/h). */
data class MafLoggedRow(val throttle: Double, val rpm: Double, val airflow: Double)

/**
 * The two airflow limits a corrected curve can run into. Both are only ever lifted. A value the map cannot store is
 * left as it is computed, so that the writer refuses it.
 */
object MafLimits {
    /**
     * KFMLDMX, the airflow above which the ECU reads the sensor as failed (ME7 FR me7-raw.txt:51004-51010). Each
     * breakpoint cell around a row whose airflow comes within [margin] of the cell is lifted to leave that margin
     * above the airflow. [roundUp] rounds to the next value the table holds.
     */
    fun kfmldmx(file: Map3d, rows: List<MafLoggedRow>, margin: Double, roundUp: (Double) -> Double): Map3d {
        val rpmColumns = rpmOnColumns(file)
        val needed = Array(file.zAxis.size) { DoubleArray(file.zAxis.first().size) }
        for (row in rows) {
            if (!row.throttle.isFinite() || !row.rpm.isFinite() || !row.airflow.isFinite()) continue
            for (y in around(file.yAxis, if (rpmColumns) row.throttle else row.rpm)) {
                for (x in around(file.xAxis, if (rpmColumns) row.rpm else row.throttle)) {
                    if (row.airflow >= (1 - margin) * file.zAxis[y][x]) {
                        needed[y][x] = maxOf(needed[y][x], row.airflow / (1 - margin))
                    }
                }
            }
        }
        val values = Array(file.zAxis.size) { y ->
            Array(file.zAxis[y].size) { x ->
                val cell = file.zAxis[y][x]
                if (needed[y][x] <= cell) cell else maxOf(cell, roundUp(needed[y][x]))
            }
        }
        return Map3d(file.xAxis.copyOf(), file.yAxis.copyOf(), values)
    }

    /**
     * MLMAX, the engine's peak airflow that the scan-tool load is worked out from (ME7 FR me7-raw.txt:263023-263025),
     * raised to the highest airflow logged.
     */
    fun mlmax(file: Double, rows: List<MafLoggedRow>, roundUp: (Double) -> Double): Double {
        val highest = highestAirflow(rows) ?: return file
        return if (highest <= file) file else maxOf(file, roundUp(highest))
    }

    fun highestAirflow(rows: List<MafLoggedRow>): Double? =
        rows.map { it.airflow }.filter { it.isFinite() }.maxOrNull()

    /** The breakpoints the ECU interpolates between at [value]: one on a breakpoint or beyond an end, else two. */
    private fun around(axis: Array<Double>, value: Double): Set<Int> {
        val below = axis.indices.lastOrNull { axis[it] <= value } ?: 0
        val above = axis.indices.firstOrNull { axis[it] >= value } ?: axis.lastIndex
        return setOf(below, above)
    }
}
