package domain.model.ldrpid

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.simulator.plant.EcuCalibrationSnapshot
import kotlin.math.abs

/**
 * Copies a calibrated boost control map (KFLDRL or KFLDIMX) onto its low-valve-lift twin
 * (KFLDRLAVS or KFLDIAVSMX). If the twin shares a moved axis's storage with the main map, it
 * carries the main map's new breakpoints on that axis; if its shape or breakpoints differ, the
 * main map is bilinearly resampled onto the twin's own axes, holding at the ends.
 */
object BoostTwin {

    fun copyToTwin(
        sourceDef: TableDefinition,
        source: Map3d,
        twinDef: TableDefinition,
        twinCurrent: Map3d,
    ): Map3d {
        val sourceRpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(source)
        val twinRpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(twinCurrent)
        val sourceNorm = if (sourceRpmOnX) Map3d.transpose(source) else source
        val twinNorm = if (twinRpmOnX) Map3d.transpose(twinCurrent) else twinCurrent

        val sourceXAddr = (if (sourceRpmOnX) sourceDef.yAxis else sourceDef.xAxis)?.address ?: 0
        val sourceYAddr = (if (sourceRpmOnX) sourceDef.xAxis else sourceDef.yAxis)?.address ?: 0
        val twinXAddr = (if (twinRpmOnX) twinDef.yAxis else twinDef.xAxis)?.address ?: 0
        val twinYAddr = (if (twinRpmOnX) twinDef.xAxis else twinDef.yAxis)?.address ?: 0

        val sharesX = sourceXAddr != 0 && sourceXAddr == twinXAddr &&
            sourceNorm.xAxis.size == twinNorm.xAxis.size
        val sharesY = sourceYAddr != 0 && sourceYAddr == twinYAddr &&
            sourceNorm.yAxis.size == twinNorm.yAxis.size

        val targetX = if (sharesX) sourceNorm.xAxis.copyOf() else twinNorm.xAxis.copyOf()
        val targetY = if (sharesY) sourceNorm.yAxis.copyOf() else twinNorm.yAxis.copyOf()

        val targetZ = if (sameAxis(targetX, sourceNorm.xAxis) && sameAxis(targetY, sourceNorm.yAxis) &&
            sourceNorm.zAxis.size == targetY.size &&
            sourceNorm.zAxis.all { it.size == targetX.size }
        ) {
            Array(sourceNorm.zAxis.size) { row -> sourceNorm.zAxis[row].copyOf() }
        } else {
            resample2d(sourceNorm, targetX, targetY)
        }

        val normalized = Map3d(targetX, targetY, targetZ)
        return if (twinRpmOnX) Map3d.transpose(normalized) else normalized
    }

    private fun sameAxis(a: Array<Double>, b: Array<Double>): Boolean =
        a.size == b.size && a.indices.all { abs(a[it] - b[it]) < 1e-9 }

    private fun resample2d(source: Map3d, targetX: Array<Double>, targetY: Array<Double>): Array<Array<Double>> {
        val rows = targetY.size.coerceAtLeast(source.zAxis.size.coerceAtMost(1))
        val cols = targetX.size.coerceAtLeast(source.zAxis.firstOrNull()?.size?.coerceAtMost(1) ?: 0)
        return Array(rows) { r ->
            val y = targetY.getOrNull(r) ?: 0.0
            val (r0, r1, ty) = bracket(source.yAxis, y)
            Array(cols) { c ->
                val x = targetX.getOrNull(c) ?: 0.0
                val (c0, c1, tx) = bracket(source.xAxis, x)
                val z00 = source.zAxis[r0][c0]
                val z01 = source.zAxis[r0][c1]
                val z10 = source.zAxis[r1][c0]
                val z11 = source.zAxis[r1][c1]
                val top = z00 + (z01 - z00) * tx
                val bot = z10 + (z11 - z10) * tx
                top + (bot - top) * ty
            }
        }
    }

    private fun bracket(axis: Array<Double>, value: Double): Triple<Int, Int, Double> {
        if (axis.size <= 1) return Triple(0, 0, 0.0)
        if (value <= axis.first()) return Triple(0, 0, 0.0)
        if (value >= axis.last()) return Triple(axis.lastIndex, axis.lastIndex, 0.0)
        for (i in 0 until axis.lastIndex) {
            val lo = axis[i]
            val hi = axis[i + 1]
            if (value <= hi) {
                val span = hi - lo
                val t = if (span <= 1e-12) 0.0 else (value - lo) / span
                return Triple(i, i + 1, t)
            }
        }
        return Triple(axis.lastIndex, axis.lastIndex, 0.0)
    }
}
