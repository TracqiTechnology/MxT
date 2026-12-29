package domain.model.maf

import domain.math.map.Map3d
import domain.model.closedloopfueling.ClosedLoopSample
import kotlin.math.abs

/**
 * What the trims still show once the new MLHFM is applied, by load and rpm on KFKHFM's own grid. MLHFM corrects by
 * sensor voltage; on a turbo engine KFKHFM is the factor on the sensor's reading after it (ME7 FR
 * me7-raw.txt:50184-50186). Only closed-loop rows are used: the map is calibrated near lambda 1 (:50345-50349).
 */
object KfkhfmResidual {
    /**
     * [file] with every cell that at least [minRows] rows are nearest to set to its value in [recorded], the table the
     * logs ran with, moved by their mean residual; the others keep the file's value. A row's residual is its trim factor
     * divided by what [after] makes of [before] at its voltage. [stored] rounds a proposed value to what the table holds.
     */
    fun propose(
        file: Map3d,
        recorded: Map3d,
        samples: List<ClosedLoopSample>,
        before: Map3d,
        after: Map3d,
        mlofsKgH: Double,
        minRows: Int,
        stored: (Double) -> Double,
    ): Map3d {
        val rpmColumns = rpmOnColumns(file)
        val rows = file.zAxis.size
        val columns = file.zAxis.first().size
        val sums = Array(rows) { DoubleArray(columns) }
        val counts = Array(rows) { IntArray(columns) }
        for (sample in samples) {
            val old = MafCurve.valueAt(before, sample.voltage) - mlofsKgH
            if (old <= 0.0) continue
            val curveFactor = (MafCurve.valueAt(after, sample.voltage) - mlofsKgH) / old
            val residual = sample.trimFactor / curveFactor
            if (!residual.isFinite() || residual <= 0.0 || !sample.rpm.isFinite() || !sample.load.isFinite()) continue
            val column = nearest(file.xAxis, if (rpmColumns) sample.rpm else sample.load)
            val row = nearest(file.yAxis, if (rpmColumns) sample.load else sample.rpm)
            sums[row][column] += residual
            counts[row][column]++
        }
        val values = Array(rows) { row ->
            Array(columns) { column ->
                if (counts[row][column] < minRows) file.zAxis[row][column]
                else stored(recorded.zAxis[row][column] * sums[row][column] / counts[row][column])
            }
        }
        return Map3d(file.xAxis.copyOf(), file.yAxis.copyOf(), values)
    }

    private fun nearest(axis: Array<Double>, value: Double): Int = axis.indices.minBy { abs(axis[it] - value) }
}
